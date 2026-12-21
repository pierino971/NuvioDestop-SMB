package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import com.nuvio.app.isDesktop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class JvmSmbTransport(
    httpServer: SmbHttpStreamServer? = null,
    private val clientFactory: () -> SMBClient = ::createDefaultSmbClient,
    private val discoveryClientFactory: () -> SMBClient = ::createDiscoverySmbClient,
) : SmbTransport {
    private val log = Logger.withTag("JvmSmbTransport")
    private val artTargets = ConcurrentHashMap<String, Pair<SmbLocation, SmbCredentials>>()
    private val httpServer: SmbHttpStreamServer = httpServer ?: SmbHttpStreamServer(
        artSourceResolver = ::resolveArtSource,
    )

    private val clientInitialized = AtomicBoolean(false)

    internal val isClientInitialized: Boolean
        get() = clientInitialized.get()

    private val closeExecutor by lazy {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "nuvio-smb-close").apply { isDaemon = true }
        }
    }

    private fun newPooledClient(): SMBClient {
        clientInitialized.set(true)
        return clientFactory()
    }

    private fun newDiscoveryClient(): SMBClient {
        clientInitialized.set(true)
        return discoveryClientFactory()
    }

    private fun closeHandleAsync(handle: ShareHandle) {
        if (handle.isClosed) return
        runCatching { closeExecutor.execute { handle.closeQuietly() } }
            .onFailure { handle.closeQuietly() }
    }

    private fun closeClientAsync(smbClient: SMBClient) {
        runCatching { closeExecutor.execute { runCatching { smbClient.close() } } }
            .onFailure { runCatching { smbClient.close() } }
    }

    private val poolLock = Any()
    private val sharePool = mutableMapOf<PoolKey, PooledShare>()
    private val connectLocks = ConcurrentHashMap<PoolKey, Any>()

    override val isSupported: Boolean = true

    override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
        withContext(Dispatchers.IO) {
            withShare(location, credentials, job = currentCoroutineContext()[Job]) { share ->
                val basePath = toSmbPath(location.basePath)
                if (basePath.isNotEmpty() && !share.folderExists(basePath)) {
                    throw ServerException(ServerFailure.NOT_FOUND, "Folder '${location.basePath}' does not exist on share '${location.share}'")
                }
                // Verify we can actually list the target directory
                share.list(basePath)
                SmbConnectionCheck(serverName = location.defaultDisplayName)
            }
        }

    override suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): List<SmbFileEntry> = withContext(Dispatchers.IO) {
        val normalizedRel = normalizeSmbRelativePath(relativePath)
        val fullShareRel = location.resolveSharePath(normalizedRel)
        val smbDirPath = toSmbPath(fullShareRel)

        withShare(location, credentials, job = currentCoroutineContext()[Job]) { share ->
            share.list(smbDirPath).mapNotNull { info ->
                val name = info.fileName ?: return@mapNotNull null
                if (name == "." || name == "..") return@mapNotNull null
                val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val entryRel = if (normalizedRel.isEmpty()) name else "$normalizedRel/$name"
                SmbFileEntry(
                    relativePath = entryRel,
                    name = name,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else info.endOfFile.coerceAtLeast(0L),
                    lastModifiedEpochMs = info.lastWriteTime?.toEpochMillis() ?: 0L,
                )
            }
        }
    }

    override suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int,
    ): String? = readBinaryFile(location, credentials, relativePath, maxBytes)?.decodeToString()

    override suspend fun readBinaryFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val fullShareRel = location.resolveSharePath(relativePath)
        val smbPath = toSmbPath(fullShareRel)
        try {
            withShare(location, credentials, job = currentCoroutineContext()[Job]) { share ->
                share.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                ).use { file ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var offset = 0L
                    while (out.size() < maxBytes) {
                        val remaining = (maxBytes - out.size()).coerceAtMost(buf.size)
                        val read = file.read(buf, offset, 0, remaining)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        offset += read
                    }
                    out.toByteArray()
                }
            }
        } catch (error: ServerException) {
            if (error.failure == ServerFailure.NOT_FOUND) null else throw error
        }
    }

    internal fun openRandomAccessSource(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        sizeBytes: Long?,
    ): SmbRandomAccessSource {
        val fullShareRel = location.resolveSharePath(relativePath)
        val smbPath = toSmbPath(fullShareRel)
        return SmbjRandomAccessSource(
            location = location,
            credentials = credentials,
            smbPath = smbPath,
            knownSizeBytes = sizeBytes,
        )
    }

    override suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?,
    ): SmbStreamHandle {
        val source = openRandomAccessSource(location, credentials, relativePath, sizeBytes)
        return httpServer.register(
            connectionId = connectionId,
            fileName = fileName,
            source = source,
        )
    }

    override fun buildArtworkUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): String? {
        val normPath = runCatching { normalizeSmbRelativePath(relativePath) }.getOrNull() ?: return null
        if (normPath.isEmpty() || !SmbArtworkLink.isArtworkExtension(normPath)) return null
        artTargets[connectionId] = location to credentials
        return httpServer.buildArtUrl(connectionId, normPath)
    }

    private fun resolveArtSource(
        connectionId: String,
        relativePath: String,
    ): Pair<String, SmbRandomAccessSource>? {
        val normPath = runCatching { normalizeSmbRelativePath(relativePath) }.getOrNull() ?: return null
        if (normPath.isEmpty() || !SmbArtworkLink.isArtworkExtension(normPath)) return null
        val target = ServerRepository.session(connectionId)?.let { session ->
            val loc = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull()
            val creds = runCatching { SmbCredentials.decode(session.token) }.getOrNull()
            if (loc != null && creds != null) loc to creds else null
        } ?: artTargets[connectionId] ?: return null
        val fileName = normPath.substringAfterLast('/').ifBlank { "poster.jpg" }
        return fileName to openRandomAccessSource(target.first, target.second, normPath, sizeBytes = null)
    }

    override fun releaseStream(token: String) {
        httpServer.unregister(token)
    }

    override suspend fun listShares(
        host: String,
        port: Int,
        credentials: SmbCredentials,
    ): List<SmbDiscoveredShare> = withContext(Dispatchers.IO) {
        val deadlineMs = System.currentTimeMillis() + SHARE_ENUM_TOTAL_TIMEOUT_MS
        if (credentials.isGuest) {
            return@withContext listSharesWithGuestFallback(host, port, deadlineMs)
        }
        val auth = AuthenticationContext(
            credentials.username,
            credentials.password.toCharArray(),
            credentials.domain.ifBlank { null },
        )
        listSharesWithAuth(host, port, auth, deadlineMs)
    }

    private suspend fun listSharesWithGuestFallback(
        host: String,
        port: Int,
        deadlineMs: Long,
    ): List<SmbDiscoveredShare> {
        var guestError: ServerException? = null
        val guestShares = try {
            listSharesWithAuth(host, port, AuthenticationContext.guest(), deadlineMs)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val mapped = mapSmbException(error)
            if (mapped.failure == ServerFailure.UNREACHABLE) throw mapped
            guestError = mapped
            log.d { "Guest SMB share enumeration failed (${mapped.failure}), trying anonymous on fresh connection" }
            null
        }
        if (!guestShares.isNullOrEmpty()) {
            return guestShares
        }
        if (!currentCoroutineContext().isActive || System.currentTimeMillis() >= deadlineMs) {
            val primary = guestError
            if (primary != null &&
                (primary.failure == ServerFailure.AUTH_REQUIRED ||
                    primary.failure == ServerFailure.FORBIDDEN ||
                    primary.failure == ServerFailure.UNREACHABLE)
            ) {
                throw primary
            }
            if (System.currentTimeMillis() >= deadlineMs && guestShares == null) {
                throw ServerException(ServerFailure.UNREACHABLE, "Timed out waiting for SMB shares on $host:$port")
            }
            return guestShares.orEmpty()
        }

        // Open a fresh isolated TCP connection + SMBClient for anonymous auth because some Windows/Samba/macOS servers
        // reject subsequent session setups or restrict IPC$ after a guest logon attempt.
        return try {
            val anonShares = listSharesWithAuth(host, port, AuthenticationContext.anonymous(), deadlineMs)
            if (anonShares.isNotEmpty() || guestShares != null) {
                anonShares
            } else {
                val primary = guestError
                if (primary != null &&
                    (primary.failure == ServerFailure.AUTH_REQUIRED || primary.failure == ServerFailure.FORBIDDEN)
                ) {
                    throw primary
                }
                emptyList()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val mapped = mapSmbException(error)
            if (guestShares != null) return guestShares
            if (mapped.failure == ServerFailure.UNREACHABLE) throw mapped
            val primary = guestError ?: mapped
            if (primary.failure == ServerFailure.AUTH_REQUIRED || primary.failure == ServerFailure.FORBIDDEN) {
                throw primary
            }
            if (mapped.failure == ServerFailure.AUTH_REQUIRED || mapped.failure == ServerFailure.FORBIDDEN) {
                throw mapped
            }
            log.d(error) { "Unable to enumerate SMB shares on $host:$port" }
            emptyList()
        }
    }

    private suspend fun listSharesWithAuth(
        host: String,
        port: Int,
        auth: AuthenticationContext,
        deadlineMs: Long,
    ): List<SmbDiscoveredShare> {
        var attempt = 0
        while (true) {
            try {
                return listSharesWithAuthOnce(host, port, auth, deadlineMs)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                val remainingMs = deadlineMs - System.currentTimeMillis()
                if (attempt == 0 &&
                    isTimeoutError(error) &&
                    currentCoroutineContext().isActive &&
                    remainingMs >= SHARE_ENUM_RETRY_MIN_REMAINING_MS
                ) {
                    log.d { "SMB share enumeration timed out on $host:$port (${remainingMs}ms remaining); retrying once for waking disk" }
                    attempt++
                    continue
                }
                throw error
            }
        }
    }

    private suspend fun listSharesWithAuthOnce(
        host: String,
        port: Int,
        auth: AuthenticationContext,
        deadlineMs: Long,
    ): List<SmbDiscoveredShare> {
        val ephemeralClient = newDiscoveryClient()
        val cancelled = AtomicBoolean(false)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null && cancelled.compareAndSet(false, true)) {
                closeClientAsync(ephemeralClient)
            }
        }
        var connection: Connection? = null
        var session: Session? = null
        try {
            val connectHost = resolveConnectHostAsync(host)
            connection = try {
                ephemeralClient.connect(connectHost, port)
            } catch (error: Throwable) {
                if (cancelled.get()) throw CancellationException("SMB share enumeration cancelled")
                throw mapSmbException(error)
            }
            session = try {
                connection.authenticate(auth)
            } catch (error: Throwable) {
                if (cancelled.get()) throw CancellationException("SMB share enumeration cancelled")
                throw mapSmbException(error)
            }
            return enumerateSharesOverSession(session, host, deadlineMs)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (cancelled.get()) throw CancellationException("SMB share enumeration cancelled")
            val mapped = mapSmbException(error)
            if (mapped.failure == ServerFailure.AUTH_REQUIRED ||
                mapped.failure == ServerFailure.FORBIDDEN ||
                mapped.failure == ServerFailure.UNREACHABLE
            ) {
                throw mapped
            }
            log.d(error) { "Unable to enumerate SMB shares on $host:$port" }
            return emptyList()
        } finally {
            cancelHandle?.dispose()
            val s = session
            val c = connection
            if (cancelled.get()) {
                closeClientAsync(ephemeralClient)
            } else {
                runCatching {
                    closeExecutor.execute {
                        runCatching { s?.close() }
                        runCatching { c?.close() }
                        runCatching { ephemeralClient.close() }
                    }
                }.onFailure {
                    runCatching { s?.close() }
                    runCatching { c?.close() }
                    runCatching { ephemeralClient.close() }
                }
            }
        }
    }

    override fun releaseConnectionStreams(connectionId: String) {
        artTargets.remove(connectionId)
        httpServer.unregisterConnection(connectionId)
    }

    fun shutdown() {
        artTargets.clear()
        httpServer.shutdown()
        val toClose = synchronized(poolLock) {
            val entries = sharePool.values.toList()
            entries.forEach { it.evicted = true }
            sharePool.clear()
            entries
        }
        toClose.forEach { it.handle.closeQuietly() }
        connectLocks.clear()
    }

    private fun <T> withShare(
        location: SmbLocation,
        credentials: SmbCredentials,
        job: Job? = null,
        block: (DiskShare) -> T,
    ): T {
        val key = poolKey(location, credentials)
        var attempt = 0
        while (true) {
            if (job?.isCancelled == true) throw CancellationException("SMB operation cancelled")
            val (pooled, reused) = try {
                leasePooledShare(key, location, credentials, job)
            } catch (error: Throwable) {
                if (error is CancellationException || job?.isCancelled == true) {
                    throw (error as? CancellationException ?: CancellationException("SMB operation cancelled"))
                }
                val mapped = mapSmbException(error)
                // Allow 1 retry on initial connection/share-mount timeout so sleeping NAS disks
                // that spin up right as the first attempt times out connect on the second try.
                if (attempt == 0 && isTimeoutError(error)) {
                    attempt++
                    continue
                }
                throw mapped
            }
            try {
                return block(pooled.handle.share)
            } catch (error: Throwable) {
                if (error is CancellationException || job?.isCancelled == true) {
                    evictPooledShare(key, pooled)
                    throw (error as? CancellationException ?: CancellationException("SMB operation cancelled"))
                }
                val mapped = mapSmbException(error)
                val preserveOnTimeout = shouldPreserveSharedHandleOnTimeout(error, pooled)
                if (attempt == 0 && !preserveOnTimeout && (isTimeoutError(error) || isStaleSessionError(error) || (reused && mapped.failure == ServerFailure.UNREACHABLE))) {
                    evictPooledShare(key, pooled)
                    attempt++
                    continue
                }
                if (!preserveOnTimeout && (mapped.failure == ServerFailure.UNREACHABLE || mapped.failure == ServerFailure.AUTH_REQUIRED)) {
                    evictPooledShare(key, pooled)
                }
                throw mapped
            } finally {
                releasePooledShare(pooled)
            }
        }
    }

    private fun poolKey(location: SmbLocation, credentials: SmbCredentials): PoolKey = PoolKey(
        host = location.host.lowercase(),
        port = location.port,
        share = location.share.lowercase(),
        domain = credentials.domain,
        username = credentials.username,
        password = credentials.password,
        guest = credentials.isGuest,
    )

    private fun leasePooledShare(
        key: PoolKey,
        location: SmbLocation,
        credentials: SmbCredentials,
        job: Job? = null,
    ): Pair<PooledShare, Boolean> {
        val staleToClose = mutableListOf<ShareHandle>()
        val existingLease: PooledShare? = synchronized(poolLock) {
            val now = System.currentTimeMillis()
            // Evict idle entries that are NOT currently in use
            val staleKeys = sharePool.entries
                .filter { it.value.activeUsers == 0 && now - it.value.lastUsedMs > POOL_IDLE_TTL_MS }
                .map { it.key }
            staleKeys.forEach { k ->
                sharePool.remove(k)?.let { removed ->
                    removed.evicted = true
                    staleToClose += removed.handle
                }
            }
            val existing = sharePool[key]
            if (existing != null && !existing.evicted && existing.handle.isAlive()) {
                existing.activeUsers++
                existing.lastUsedMs = now
                existing
            } else {
                if (existing != null) {
                    sharePool.remove(key)
                    existing.evicted = true
                    if (existing.activeUsers == 0) staleToClose += existing.handle
                }
                null
            }
        }
        staleToClose.forEach(::closeHandleAsync)
        if (existingLease != null) return existingLease to true

        // Serialize connection creation per target key WITHOUT holding global poolLock during network I/O.
        val keyLock = connectLocks.computeIfAbsent(key) { Any() }
        synchronized(keyLock) {
            val rechecked: PooledShare? = synchronized(poolLock) {
                val existing = sharePool[key]
                if (existing != null && !existing.evicted && existing.handle.isAlive()) {
                    existing.activeUsers++
                    existing.lastUsedMs = System.currentTimeMillis()
                    existing
                } else {
                    null
                }
            }
            if (rechecked != null) return rechecked to true

            val created = openShareHandle(location, credentials, job)
            val pooled = PooledShare(
                handle = created,
                lastUsedMs = System.currentTimeMillis(),
                activeUsers = 1,
            )
            val replaced = synchronized(poolLock) {
                val prev = sharePool.put(key, pooled)
                if (prev != null) {
                    prev.evicted = true
                    if (prev.activeUsers == 0) prev.handle else null
                } else {
                    null
                }
            }
            replaced?.let(::closeHandleAsync)
            return pooled to false
        }
    }

    private fun releasePooledShare(pooled: PooledShare) {
        val shouldClose = synchronized(poolLock) {
            pooled.activeUsers = (pooled.activeUsers - 1).coerceAtLeast(0)
            pooled.lastUsedMs = System.currentTimeMillis()
            pooled.evicted && pooled.activeUsers == 0
        }
        if (shouldClose) {
            closeHandleAsync(pooled.handle)
        }
    }

    private fun evictPooledShare(key: PoolKey, pooled: PooledShare) {
        val shouldClose = synchronized(poolLock) {
            if (sharePool[key] === pooled) {
                sharePool.remove(key)
            }
            pooled.evicted = true
            pooled.activeUsers == 0
        }
        if (shouldClose) {
            closeHandleAsync(pooled.handle)
        }
    }

    private fun shouldPreserveSharedHandleOnTimeout(error: Throwable, pooled: PooledShare): Boolean {
        val (activeUsers, evicted) = synchronized(poolLock) { pooled.activeUsers to pooled.evicted }
        return shouldPreserveSharedHandleOnTimeout(
            error = error,
            activeUsers = activeUsers,
            evicted = evicted,
            handleAlive = pooled.handle.isAlive(),
        )
    }

    private fun isStaleSessionError(error: Throwable): Boolean =
        Companion.isStaleSessionError(error)

    private fun openShareHandle(
        location: SmbLocation,
        credentials: SmbCredentials,
        job: Job? = null,
    ): ShareHandle {
        if (job?.isCancelled == true) throw CancellationException("SMB connection cancelled")
        if (credentials.isGuest) {
            return try {
                openShareHandleWithAuth(location, AuthenticationContext.guest(), job)
            } catch (guestError: Throwable) {
                if (guestError is Error || guestError is CancellationException || guestError is InterruptedException) {
                    throw guestError
                }
                if (job?.isCancelled == true) throw CancellationException("SMB connection cancelled")
                val mapped = mapSmbException(guestError)
                if (mapped.failure == ServerFailure.UNREACHABLE) throw mapped
                log.d { "Guest SMB connect failed (${mapped.failure}), trying anonymous auth on fresh connection" }
                openShareHandleWithAuth(location, AuthenticationContext.anonymous(), job)
            }
        }
        val auth = AuthenticationContext(
            credentials.username,
            credentials.password.toCharArray(),
            credentials.domain.ifBlank { null },
        )
        return openShareHandleWithAuth(location, auth, job)
    }

    private fun openShareHandleWithAuth(
        location: SmbLocation,
        auth: AuthenticationContext,
        job: Job? = null,
    ): ShareHandle {
        if (job?.isCancelled == true) throw CancellationException("SMB connection cancelled")
        val isolatedClient = newPooledClient()
        val cancelled = AtomicBoolean(false)
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null && cancelled.compareAndSet(false, true)) {
                closeClientAsync(isolatedClient)
            }
        }
        var connection: Connection? = null
        var session: Session? = null
        try {
            val connectHost = resolveConnectHostBlocking(location.host)
            connection = try {
                isolatedClient.connect(connectHost, location.port)
            } catch (error: Throwable) {
                if (cancelled.get() || job?.isCancelled == true) {
                    throw CancellationException("SMB connection cancelled")
                }
                throw mapSmbException(error)
            }

            session = try {
                connection.authenticate(auth)
            } catch (error: Throwable) {
                if (cancelled.get() || job?.isCancelled == true) {
                    throw CancellationException("SMB authentication cancelled")
                }
                throw mapSmbException(error)
            }

            val share: DiskShare = try {
                val rawShare = session.connectShare(location.share)
                rawShare as? DiskShare ?: run {
                    runCatching { rawShare.close() }
                    throw ServerException(ServerFailure.UNSUPPORTED, "Share '${location.share}' is not a disk share")
                }
            } catch (error: Throwable) {
                if (cancelled.get() || job?.isCancelled == true) {
                    throw CancellationException("SMB share connect cancelled")
                }
                throw mapSmbException(error)
            }

            if (cancelled.get() || job?.isCancelled == true) {
                val handle = ShareHandle(isolatedClient, connection, session, share)
                closeHandleAsync(handle)
                throw CancellationException("SMB connection cancelled")
            }

            return ShareHandle(isolatedClient, connection, session, share)
        } catch (error: Throwable) {
            val s = session
            val c = connection
            runCatching {
                closeExecutor.execute {
                    runCatching { s?.close() }
                    runCatching { c?.close() }
                    runCatching { isolatedClient.close() }
                }
            }.onFailure {
                runCatching { s?.close() }
                runCatching { c?.close() }
                runCatching { isolatedClient.close() }
            }
            throw error
        } finally {
            cancelHandle?.dispose()
        }
    }

    private inner class SmbjRandomAccessSource(
        private val location: SmbLocation,
        private val credentials: SmbCredentials,
        private val smbPath: String,
        private val knownSizeBytes: Long?,
    ) : SmbRandomAccessSource {
        @Volatile
        private var cachedSize: Long? = knownSizeBytes?.takeIf { it > 0L }

        override fun sizeBytes(): Long {
            cachedSize?.let { return it }
            return withShare(location, credentials) { share ->
                val info = share.getFileInformation(smbPath)
                val size = info.standardInformation.endOfFile.coerceAtLeast(0L)
                cachedSize = size
                size
            }
        }

        override fun openReader(): SmbByteReader {
            val key = poolKey(location, credentials)
            fun openFileOnPooledShare(): Pair<PooledShare, SmbFile> {
                var attempt = 0
                while (true) {
                    val (pooled, reused) = try {
                        leasePooledShare(key, location, credentials)
                    } catch (error: Throwable) {
                        val mapped = mapSmbException(error)
                        if (attempt == 0 && isTimeoutError(error)) {
                            attempt++
                            continue
                        }
                        throw mapped
                    }
                    val file: SmbFile = try {
                        pooled.handle.share.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null,
                        )
                    } catch (error: Throwable) {
                        val mapped = mapSmbException(error)
                        if (attempt == 0 && (isTimeoutError(error) || isStaleSessionError(error) || (reused && mapped.failure == ServerFailure.UNREACHABLE))) {
                            evictPooledShare(key, pooled)
                            releasePooledShare(pooled)
                            attempt++
                            continue
                        }
                        if (mapped.failure == ServerFailure.UNREACHABLE || mapped.failure == ServerFailure.AUTH_REQUIRED) {
                            evictPooledShare(key, pooled)
                        }
                        releasePooledShare(pooled)
                        throw mapped
                    }
                    return pooled to file
                }
            }

            val initial = openFileOnPooledShare()
            val readerClosed = AtomicBoolean(false)
            val readerLock = Any()
            var currentPooled = initial.first
            var currentFile = initial.second
            return object : SmbByteReader {
                override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                    synchronized(readerLock) {
                        if (readerClosed.get()) return -1
                        return try {
                            currentFile.read(buffer, offset, 0, length)
                        } catch (error: Throwable) {
                            if (
                                isStaleSessionError(error) &&
                                !readerClosed.get() &&
                                !Thread.currentThread().isInterrupted
                            ) {
                                evictPooledShare(key, currentPooled)
                                runCatching { currentFile.close() }
                                releasePooledShare(currentPooled)
                                val reopened = openFileOnPooledShare()
                                currentPooled = reopened.first
                                currentFile = reopened.second
                                currentFile.read(buffer, offset, 0, length)
                            } else {
                                throw error
                            }
                        }
                    }
                }

                override fun close() {
                    if (readerClosed.compareAndSet(false, true)) {
                        synchronized(readerLock) {
                            runCatching { currentFile.close() }
                            releasePooledShare(currentPooled)
                        }
                    }
                }
            }
        }
    }

    private data class PoolKey(
        val host: String,
        val port: Int,
        val share: String,
        val domain: String,
        val username: String,
        val password: String,
        val guest: Boolean,
    ) {
        override fun toString(): String = "PoolKey(host=$host, port=$port, share=$share, user=$username, guest=$guest)"
    }

    private class PooledShare(
        val handle: ShareHandle,
        var lastUsedMs: Long,
        var activeUsers: Int = 0,
        var evicted: Boolean = false,
    )

    private class ShareHandle(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
    ) {
        private val closed = AtomicBoolean(false)

        val isClosed: Boolean
            get() = closed.get()

        fun isAlive(): Boolean =
            !closed.get() && runCatching { connection.isConnected && share.isConnected }.getOrDefault(false)

        fun closeQuietly() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    companion object {
        private const val POOL_IDLE_TTL_MS = 300_000L
        private const val SHARE_ENUM_TOTAL_TIMEOUT_MS = 55_000L
        private const val SHARE_ENUM_RETRY_MIN_REMAINING_MS = 8_000L
        private const val DESKTOP_READ_BUFFER_BYTES = 1024 * 1024
        private const val ANDROID_READ_BUFFER_BYTES = 512 * 1024
        private val AUTH_NT_STATUS_CODES = setOf(
            0xC0000064L, // STATUS_NO_SUCH_USER
            0xC000006AL, // STATUS_WRONG_PASSWORD
            0xC000006DL, // STATUS_LOGON_FAILURE
            0xC0000071L, // STATUS_PASSWORD_EXPIRED
            0xC0000072L, // STATUS_ACCOUNT_DISABLED
            0xC0000234L, // STATUS_ACCOUNT_LOCKED_OUT
        )
        internal fun toSmbPath(relativePath: String): String =
            normalizeSmbRelativePath(relativePath).replace('/', '\\')

        private suspend fun resolveConnectHostAsync(host: String): String {
            if (TailscaleRepository.activeSocksEndpoint() == null && TailscaleRepository.isTailscaleOverlayHost(host)) {
                TailscaleRepository.awaitSocksEndpoint(host, 8_000L)
            }
            return TailscaleRepository.resolvePeerIp(host) ?: host
        }

        private fun resolveConnectHostBlocking(host: String): String {
            if (TailscaleRepository.activeSocksEndpoint() == null && TailscaleRepository.isTailscaleOverlayHost(host)) {
                runBlocking { TailscaleRepository.awaitSocksEndpoint(host, 8_000L) }
            }
            return TailscaleRepository.resolvePeerIp(host) ?: host
        }

        private fun createDefaultSmbClient(): SMBClient {
            val config = SmbConfig.builder()
                .withSocketFactory(TailscaleAwareSocketFactory())
                .withDialects(
                    SMB2Dialect.SMB_3_1_1,
                    SMB2Dialect.SMB_3_0_2,
                    SMB2Dialect.SMB_3_0,
                    SMB2Dialect.SMB_2_1,
                    SMB2Dialect.SMB_2_0_2,
                )
                .withMultiProtocolNegotiate(true)
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(40, TimeUnit.SECONDS)
                .withReadBufferSize(if (isDesktop) DESKTOP_READ_BUFFER_BYTES else ANDROID_READ_BUFFER_BYTES)
                .withDfsEnabled(false)
                .build()
            return SMBClient(config)
        }

        private fun createDiscoverySmbClient(): SMBClient {
            val config = SmbConfig.builder()
                .withSocketFactory(TailscaleAwareSocketFactory())
                .withDialects(
                    SMB2Dialect.SMB_3_1_1,
                    SMB2Dialect.SMB_3_0_2,
                    SMB2Dialect.SMB_3_0,
                    SMB2Dialect.SMB_2_1,
                    SMB2Dialect.SMB_2_0_2,
                )
                .withMultiProtocolNegotiate(true)
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(35, TimeUnit.SECONDS)
                .withReadBufferSize(if (isDesktop) DESKTOP_READ_BUFFER_BYTES else ANDROID_READ_BUFFER_BYTES)
                .withDfsEnabled(false)
                .build()
            return SMBClient(config)
        }

        internal fun <T> authenticateWithFallback(
            credentials: SmbCredentials,
            onGuestFallback: (ServerFailure) -> Unit = {},
            authenticateBlock: (AuthenticationContext) -> T,
        ): T {
            if (credentials.isGuest) {
                return try {
                    authenticateBlock(AuthenticationContext.guest())
                } catch (guestError: Throwable) {
                    if (guestError is Error || guestError is CancellationException || guestError is InterruptedException) {
                        throw guestError
                    }
                    val mapped = mapSmbException(guestError)
                    if (mapped.failure == ServerFailure.UNREACHABLE) throw guestError
                    onGuestFallback(mapped.failure)
                    authenticateBlock(AuthenticationContext.anonymous())
                }
            }
            val auth = AuthenticationContext(
                credentials.username,
                credentials.password.toCharArray(),
                credentials.domain.ifBlank { null },
            )
            return authenticateBlock(auth)
        }

        internal fun isStaleSessionError(error: Throwable): Boolean {
            if (Thread.currentThread().isInterrupted) return false
            val chain = generateSequence(error) { it.cause }.toList()
            if (chain.any { it is InterruptedException || it is CancellationException }) {
                return false
            }
            return chain.any { cause ->
                when (cause) {
                    is SMBApiException -> cause.status == NtStatus.STATUS_USER_SESSION_DELETED ||
                        cause.status == NtStatus.STATUS_NETWORK_SESSION_EXPIRED ||
                        cause.status == NtStatus.STATUS_NETWORK_NAME_DELETED ||
                        cause.status == NtStatus.STATUS_FILE_CLOSED ||
                        cause.status == NtStatus.STATUS_CONNECTION_DISCONNECTED ||
                        cause.status == NtStatus.STATUS_CONNECTION_RESET ||
                        cause.statusCode == 0xC0000008L // STATUS_INVALID_HANDLE
                    is IOException, is TimeoutException -> true
                    else -> false
                }
            }
        }

        internal fun isTimeoutError(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any {
                it is TimeoutException || it is java.net.SocketTimeoutException
            }

        internal fun shouldPreserveSharedHandleOnTimeout(
            error: Throwable,
            activeUsers: Int,
            evicted: Boolean,
            handleAlive: Boolean,
        ): Boolean = isTimeoutError(error) && activeUsers > 1 && !evicted && handleAlive

        internal fun mapSmbException(error: Throwable): ServerException {
            if (error is ServerException) return error
            val chain = generateSequence(error) { it.cause }.toList()
            chain.firstOrNull { it is ServerException }?.let { return it as ServerException }
            chain.firstOrNull { it is SMBApiException }?.let { apiErr ->
                val smbErr = apiErr as SMBApiException
                val failure = when {
                    smbErr.status == NtStatus.STATUS_LOGON_FAILURE ||
                        smbErr.status == NtStatus.STATUS_ACCOUNT_DISABLED ||
                        smbErr.status == NtStatus.STATUS_PASSWORD_EXPIRED ||
                        smbErr.status == NtStatus.STATUS_USER_SESSION_DELETED ||
                        smbErr.status == NtStatus.STATUS_NETWORK_SESSION_EXPIRED ||
                        smbErr.statusCode in AUTH_NT_STATUS_CODES -> ServerFailure.AUTH_REQUIRED

                    smbErr.status == NtStatus.STATUS_ACCESS_DENIED ||
                        smbErr.status == NtStatus.STATUS_SHARING_VIOLATION -> ServerFailure.FORBIDDEN

                    smbErr.status == NtStatus.STATUS_BAD_NETWORK_NAME ||
                        smbErr.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
                        smbErr.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND ||
                        smbErr.status == NtStatus.STATUS_NO_SUCH_FILE -> ServerFailure.NOT_FOUND

                    else -> ServerFailure.FAILED
                }
                return ServerException(failure, smbErr.message, cause = error)
            }
            if (chain.any { it is IOException || it is TimeoutException || it is UnresolvedAddressException }) {
                return ServerException(ServerFailure.UNREACHABLE, error.message, cause = error)
            }
            return ServerException(ServerFailure.FAILED, error.message, cause = error)
        }
    }
}
