package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerCapability
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerEpisode
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerFileDetailEntry
import com.nuvio.app.features.servers.ServerIndexEntry
import com.nuvio.app.features.servers.ServerItemDetails
import com.nuvio.app.features.servers.ServerItemFileDetails
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPage
import com.nuvio.app.features.servers.ServerPlayMethod
import com.nuvio.app.features.servers.ServerPlaybackEvent
import com.nuvio.app.features.servers.ServerPlaybackEventType
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackSession
import com.nuvio.app.features.servers.ServerPlaybackTarget
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerSignIn
import com.nuvio.app.features.servers.ServerTitle
import com.nuvio.app.features.servers.ServerTitleQuery
import com.nuvio.app.features.servers.tailscale.TailnetPlatformService
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.time.Clock

internal class SmbProvider(
    private val transportProvider: () -> SmbTransport = { SmbPlatformBackend.transport },
    private val discoveryProvider: () -> SmbNetworkDiscovery = { SmbPlatformBackend.discovery },
    private val enricher: SmbMetadataEnricher = SmbMetadataEnricher(),
    private val indexStorageRead: (String) -> String? = DEFAULT_INDEX_READ,
    private val indexStorageWrite: (String, String?) -> Unit = DEFAULT_INDEX_WRITE,
    private val indexStorageClear: () -> Unit = SmbIndexStorage::clearAll,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val syncSavedItems: (String, List<LibraryItem>) -> Unit = { connectionId, items ->
        LibraryRepository.syncServerConnectionItems(connectionId, items)
    },
    private val removeSavedItems: (String) -> Unit = { connectionId ->
        LibraryRepository.removeServerConnectionItems(connectionId)
    },
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ServerProvider {
    constructor(
        transport: SmbTransport,
        discoveryProvider: () -> SmbNetworkDiscovery = { EmptySmbNetworkDiscovery },
        enricher: SmbMetadataEnricher = SmbMetadataEnricher(),
        indexStorageRead: (String) -> String? = DEFAULT_INDEX_READ,
        indexStorageWrite: (String, String?) -> Unit = DEFAULT_INDEX_WRITE,
        indexStorageClear: () -> Unit = SmbIndexStorage::clearAll,
        nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        syncSavedItems: (String, List<LibraryItem>) -> Unit = { connectionId, items ->
            LibraryRepository.syncServerConnectionItems(connectionId, items)
        },
        removeSavedItems: (String) -> Unit = { connectionId ->
            LibraryRepository.removeServerConnectionItems(connectionId)
        },
        workDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        transportProvider = { transport },
        discoveryProvider = discoveryProvider,
        enricher = enricher,
        indexStorageRead = indexStorageRead,
        indexStorageWrite = indexStorageWrite,
        indexStorageClear = indexStorageClear,
        nowMs = nowMs,
        syncSavedItems = syncSavedItems,
        removeSavedItems = removeSavedItems,
        workDispatcher = workDispatcher,
        ioDispatcher = ioDispatcher,
    )

    private val useStreamingIndexRead: Boolean = indexStorageRead === DEFAULT_INDEX_READ
    private val useStreamingIndexWrite: Boolean = indexStorageWrite === DEFAULT_INDEX_WRITE

    private val log = Logger.withTag("SmbProvider")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val transportLazy = lazy { transportProvider() }
    private val transport: SmbTransport
        get() = transportLazy.value
    private val indexer by lazy { SmbIndexer(transport = transport, enricher = enricher, nowMs = nowMs) }

    private val lock = SynchronizedObject()
    private val connectionMutexes = mutableMapOf<String, Mutex>()
    private val connectionLoadLocks = mutableMapOf<String, SynchronizedObject>()
    private val connectionGenerations = mutableMapOf<String, Long>()
    private val connectionAuthFingerprints = mutableMapOf<String, String>()
    private val memoryIndexes = mutableMapOf<String, SmbConnectionIndex>()
    private val syncedSavedConnections = mutableSetOf<String>()
    private val playbackTokens = mutableMapOf<String, Pair<String, List<String>>>()
    // LinkedHashMap preserving access/insertion order for bounded LRU eviction (token, url).
    private val localArtUrls = linkedMapOf<String, Pair<String, String>>()

    private val _progress = MutableStateFlow<Map<String, SmbIndexProgress>>(emptyMap())
    val progress: StateFlow<Map<String, SmbIndexProgress>> = _progress.asStateFlow()

    private val _summaries = MutableStateFlow<Map<String, SmbIndexSummary>>(emptyMap())
    val summaries: StateFlow<Map<String, SmbIndexSummary>> = _summaries.asStateFlow()

    private val _indexFailures = MutableStateFlow<Map<String, ServerFailure>>(emptyMap())
    val indexFailures: StateFlow<Map<String, ServerFailure>> = _indexFailures.asStateFlow()

    override val id: String = ID
    override val displayName: String = "SMB"
    override val capabilities: Set<ServerCapability> = setOf(
        ServerCapability.SEARCH,
        ServerCapability.EXTERNAL_ID_LOOKUP,
    )
    override val minimumVersion: String = "SMB 2.0"
    override val syncsWithAccount: Boolean = false
    override val preservesLibrarySelectionOnReconnect: Boolean = false

    override fun updateLibrarySelection(
        libraries: List<ServerLibrary>,
        libraryId: String,
        selected: Boolean,
    ): List<ServerLibrary> {
        val targetPath = normalizeSmbRelativePath(libraryId)
        val targetLib = libraries.firstOrNull { normalizeSmbRelativePath(it.id).equals(targetPath, ignoreCase = true) }
        val targetIsIndexed = targetLib?.browseOnly != true
        return libraries.map { library ->
            val currentPath = normalizeSmbRelativePath(library.id)
            when {
                currentPath.equals(targetPath, ignoreCase = true) -> library.copy(selected = selected)
                // Only de-overlap two indexed folders; browse-only folders can coexist inside or beside indexed folders.
                selected && targetIsIndexed && !library.browseOnly && smbPathsOverlap(currentPath, targetPath) ->
                    library.copy(selected = false)
                else -> library
            }
        }
    }

    override fun catalogVersion(connectionId: String): Long {
        _summaries.value[connectionId]?.indexedAtEpochMs?.let { return it }
        synchronized(lock) { memoryIndexes[connectionId]?.indexedAtEpochMs }?.let { if (it > 0L) return it }
        if (useStreamingIndexRead) {
            val sidecar = runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                .getOrNull()
                ?.takeIf { it.version == SMB_INDEX_VERSION }
            if (sidecar != null) {
                val summary = sidecar.toSummary()
                _summaries.update { if (connectionId in it) it else it + (connectionId to summary) }
                return sidecar.indexedAtEpochMs
            }
        }
        return 0L
    }

    override suspend fun signIn(address: String, username: String, password: String): ServerSignIn =
        signIn(
            address = address,
            username = username,
            password = password,
            domain = "",
            guest = username.isBlank() && password.isBlank(),
            displayName = "",
            customFolders = emptyList(),
            autoAddToSaved = true,
        )

    suspend fun signIn(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
        displayName: String,
        customFolders: List<SmbFolderConfig>,
        autoAddToSaved: Boolean = true,
    ): ServerSignIn {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
            customFolders = customFolders.map { folder ->
                folder.copy(path = normalizeSmbRelativePath(folder.path))
            }.distinctBy { it.path.lowercase() },
            autoAddToSaved = autoAddToSaved,
        )
        val check = transport.testConnection(parsed.location, credentials)
        val defaultName = check.serverName
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals(parsed.location.host, ignoreCase = true) }
            ?: parsed.location.defaultDisplayName
        val name = displayName.trim().ifEmpty { defaultName }
        return ServerSignIn(
            address = parsed.location.canonicalUrl,
            serverName = name,
            serverId = parsed.location.serverId,
            userId = credentials.remoteUserId,
            userName = credentials.displayUserName,
            token = credentials.encode(),
        )
    }

    suspend fun discoverShares(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
    ): Pair<SmbHostTarget, List<SmbDiscoveredShare>> {
        requireSupported()
        val hostTarget = SmbLocation.parseHostOnly(address) ?: run {
            val parsed = SmbLocation.parse(address)
            SmbHostTarget(
                host = parsed.location.host,
                port = parsed.location.port,
                embeddedDomain = parsed.embeddedDomain,
                embeddedUsername = parsed.embeddedUsername,
                embeddedPassword = parsed.embeddedPassword,
            )
        }
        val effectiveUser = username.trim().ifEmpty { hostTarget.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else hostTarget.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { hostTarget.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        val shares = transport.listShares(hostTarget.host, hostTarget.port, credentials)
        return hostTarget to shares
    }

    val supportsNetworkDiscovery: Boolean
        get() = discoveryProvider().isSupported

    fun discoverNetworkServers(timeoutMs: Long = 4_000L): Flow<List<DiscoveredSmbServer>> =
        discoveryProvider().discoverServers(timeoutMs)

    suspend fun discoverFolders(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
    ): Pair<SmbLocation, List<SmbFolderConfig>> {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        val folders = autoDiscoverFolders(parsed.location, credentials)
        return parsed.location to folders
    }

    suspend fun listSubfolders(
        address: String,
        username: String,
        password: String,
        domain: String,
        guest: Boolean,
        relativePath: String,
    ): List<SmbFileEntry> {
        requireSupported()
        val parsed = SmbLocation.parse(address)
        val effectiveUser = username.trim().ifEmpty { parsed.embeddedUsername }
        val effectivePass = if (password.isNotEmpty()) password else parsed.embeddedPassword
        val effectiveDomain = domain.trim().ifEmpty { parsed.embeddedDomain }
        val credentials = SmbCredentials.fromInputs(
            username = effectiveUser,
            password = effectivePass,
            domain = effectiveDomain,
            guest = guest && effectiveUser.isBlank() && effectivePass.isBlank(),
        )
        return transport.listDirectory(parsed.location, credentials, normalizeSmbRelativePath(relativePath))
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
    }

    override suspend fun libraries(session: ServerSession): List<ServerLibrary> {
        requireSupported()
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        if (credentials.customFolders.isNotEmpty()) {
            val existingById = session.connection.libraries.associateBy {
                normalizeSmbRelativePath(it.id).lowercase()
            }
            val configured = credentials.customFolders.map { folder ->
                val normPath = normalizeSmbRelativePath(folder.path)
                ServerLibrary(
                    id = normPath,
                    name = folder.name.ifBlank {
                        folder.path.substringAfterLast('/').ifBlank { location.defaultLibraryName }
                    },
                    kind = folder.kind,
                    selected = folder.selected,
                    browseOnly = folder.browseOnly,
                )
            }
            // If the user currently has the share root selected for indexing (not browseOnly), don't duplicate child folders.
            val existingRoot = existingById[""]
            val effectiveRootSelected = if (existingRoot != null) {
                existingRoot.selected && !existingRoot.browseOnly
            } else {
                configured.firstOrNull { it.id.isEmpty() }?.let { it.selected && !it.browseOnly } ?: false
            }
            if (effectiveRootSelected) return configured

            val configuredIds = configured.mapTo(mutableSetOf()) { it.id.lowercase() }
            val nonRootKnownIds = (configuredIds + existingById.keys).filter { it.isNotEmpty() }
            // Re-discover top-level folders so "Refresh libraries" picks up newly added NAS folders
            // without duplicating ancestors or descendants of already-configured subfolders.
            val newlyDiscovered = runCatching { autoDiscoverFolders(location, credentials) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                .orEmpty()
                .filter { folder ->
                    val normalized = normalizeSmbRelativePath(folder.path)
                    normalized.isNotEmpty() &&
                        normalized.lowercase() !in configuredIds &&
                        nonRootKnownIds.none { existingId -> smbPathsOverlap(existingId, normalized) }
                }
                .map { folder ->
                    ServerLibrary(
                        id = normalizeSmbRelativePath(folder.path),
                        name = folder.name,
                        kind = folder.kind,
                        selected = false,
                        browseOnly = folder.browseOnly,
                    )
                }
            return configured + newlyDiscovered
        }
        return autoDiscoverFolders(location, credentials).map { folder ->
            ServerLibrary(
                id = folder.path,
                name = folder.name,
                kind = folder.kind,
                selected = folder.selected,
                browseOnly = folder.browseOnly,
            )
        }
    }

    override suspend fun libraryPage(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        requireSupported()
        if (library.browseOnly) return ServerPage(items = emptyList(), totalCount = 0)
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        return pageFromIndexedLibrary(session, library, indexed, start, limit)
    }

    /**
     * Reads a page from the already-cached SMB index without triggering a cold-start full SMB scan.
     * Used by HomeRepository so cold launch never kicks off expensive NAS directory walks.
     */
    internal suspend fun libraryPageFromCacheOnly(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        requireSupported()
        if (library.browseOnly) return ServerPage(items = emptyList(), totalCount = 0)
        val cachedIndex = cachedIndexOrLoad(session.connection.id) ?: return ServerPage(items = emptyList(), totalCount = 0)
        val cachedLib = cachedIndex.libraries[library.id]?.takeIf { it.kind == library.kind }
            ?: return ServerPage(items = emptyList(), totalCount = 0)
        return pageFromIndexedLibrary(session, library, cachedLib, start, limit)
    }

    private suspend fun pageFromIndexedLibrary(
        session: ServerSession,
        library: ServerLibrary,
        indexed: SmbIndexedLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        val orderedItems = orderedPageItems(indexed, library.kind)
        val safeStart = start.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val pageSlice = if (safeStart >= orderedItems.size) {
            emptyList()
        } else {
            orderedItems.subList(safeStart, (safeStart + safeLimit).coerceAtMost(orderedItems.size))
        }
        // Register local artwork proxy URLs ONLY for items actually included in this page slice.
        val artPaths = buildList {
            pageSlice.forEach { entry ->
                when (entry) {
                    is PageItem.Movie -> {
                        val m = entry.movie
                        if (m.metadata.posterUrl == null) m.localPosterPath?.let(::add)
                        if (m.metadata.backdropUrl == null) m.localBackdropPath?.let(::add)
                        if (m.metadata.logoUrl == null) m.localLogoPath?.let(::add)
                    }
                    is PageItem.Series -> {
                        val s = entry.series
                        if (s.metadata.posterUrl == null) s.localPosterPath?.let(::add)
                        if (s.metadata.backdropUrl == null) s.localBackdropPath?.let(::add)
                        if (s.metadata.logoUrl == null) s.localLogoPath?.let(::add)
                    }
                }
            }
        }
        val mapper = mapperFor(session, artPaths)
        val titles = pageSlice.map { entry ->
            when (entry) {
                is PageItem.Movie -> mapper.movieTitle(entry.movie)
                is PageItem.Series -> mapper.seriesTitle(entry.series)
            }
        }
        return ServerPage(items = titles, totalCount = orderedItems.size)
    }

    /**
     * Lists a single SMB directory on demand for unindexed ("Bookshelf / Temporary") browsing.
     * Never recursively prefetches subdirectories and never touches the library index.
     */
    suspend fun browseDirectory(
        connectionId: String,
        relativePath: String,
    ): List<SmbBrowseItem> {
        requireSupported()
        val session = ServerRepository.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED, "SMB session unavailable")
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val normalized = normalizeSmbRelativePath(relativePath)
        val entries = transport.listDirectory(location, credentials, normalized)
        val dirs = entries
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
            .map { dir ->
                SmbBrowseItem(
                    relativePath = normalizeSmbRelativePath(dir.relativePath),
                    name = dir.name,
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModifiedEpochMs = dir.lastModifiedEpochMs,
                    parsedTitle = dir.name,
                )
            }
        val videos = entries
            .filter {
                !it.isDirectory &&
                    SmbFilenameParser.isVideoFile(it.name) &&
                    !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes)
            }
            .sortedBy { it.name.lowercase() }
            .map { file ->
                val normPath = normalizeSmbRelativePath(file.relativePath)
                val parsed = SmbFilenameParser.parseMediaFile(normPath, ServerMediaKind.MIXED)
                val displayTitle = buildString {
                    append(parsed.title.ifBlank { file.name.substringBeforeLast('.') })
                    if (parsed.isEpisode && parsed.season != null && parsed.episode != null) {
                        val sStr = parsed.season.toString().padStart(2, '0')
                        val eStr = parsed.episode.toString().padStart(2, '0')
                        append(" · S").append(sStr).append('E').append(eStr)
                    } else if (parsed.year != null) {
                        append(" (").append(parsed.year).append(')')
                    }
                }
                SmbBrowseItem(
                    relativePath = normPath,
                    name = file.name,
                    isDirectory = false,
                    sizeBytes = file.sizeBytes,
                    lastModifiedEpochMs = file.lastModifiedEpochMs,
                    parsedTitle = displayTitle,
                    resolution = parsed.quality.resolution,
                    hdr = parsed.quality.hdr,
                    container = parsed.quality.container,
                )
            }
        return dirs + videos
    }

    /**
     * Opens a direct playback stream for an unindexed browse-only SMB file, attaching any
     * matching sidecar subtitles found in the same directory or a Subs/Subtitles folder.
     * Never triggers indexing or touches Saved library state.
     */
    suspend fun prepareDirectFilePlayback(
        connectionId: String,
        file: SmbBrowseItem,
    ): Pair<ServerSession, ServerPlaybackSession> {
        requireSupported()
        val session = ServerRepository.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED, "SMB session unavailable")
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val normPath = normalizeSmbRelativePath(file.relativePath)

        val videoHandle = transport.openStreamUrl(
            connectionId = connectionId,
            location = location,
            credentials = credentials,
            relativePath = normPath,
            fileName = file.name,
            sizeBytes = file.sizeBytes.takeIf { it > 0L },
        )

        val registeredTokens = mutableListOf(videoHandle.token)
        val parentDir = normPath.substringBeforeLast('/', "")
        val subtitles = runCatching {
            val dirEntries = transport.listDirectory(location, credentials, parentDir)
            val siblingSubs = dirEntries.filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
            val videoCount = dirEntries.count { !it.isDirectory && SmbFilenameParser.isVideoFile(it.name) }
            val subDirSubs = mutableListOf<SmbFileEntry>()
            for (subDir in dirEntries.filter { it.isDirectory && it.name.trim().lowercase() in SmbFilenameParser.SUBTITLE_DIR_NAMES }) {
                val subEntries = runCatching { transport.listDirectory(location, credentials, subDir.relativePath) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                    .orEmpty()
                subEntries
                    .filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
                    .forEach { subDirSubs += it }
            }
            val matched = SmbFilenameParser.matchSidecarSubtitles(
                videoFileName = file.name,
                siblingSubtitles = siblingSubs,
                subDirSubtitles = subDirSubs,
                singleVideoInDir = videoCount <= 1,
            )
            matched.mapNotNull { sub ->
                runCatching {
                    val handle = transport.openStreamUrl(
                        connectionId = connectionId,
                        location = location,
                        credentials = credentials,
                        relativePath = sub.relativePath,
                        fileName = sub.fileName,
                        sizeBytes = null,
                    )
                    registeredTokens += handle.token
                    StreamSubtitle(
                        url = handle.url,
                        language = sub.language,
                        name = sub.label,
                    )
                }.getOrNull()
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())

        synchronized(lock) {
            playbackTokens[videoHandle.token] = connectionId to registeredTokens
        }

        val playbackSession = ServerPlaybackSession(
            target = ServerPlaybackTarget(
                item = ServerItemRef(connectionId, "browse:$normPath"),
                mediaSourceId = normPath,
            ),
            mediaSourceId = normPath,
            url = videoHandle.url,
            headers = emptyMap(),
            subtitles = subtitles,
            playSessionId = videoHandle.token,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
        return session to playbackSession
    }

    override suspend fun details(session: ServerSession, itemId: String): ServerItemDetails {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)

        // Check movies
        index.libraries.values.forEach { lib ->
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                val artPaths = listOfNotNull(
                    movie.localPosterPath.takeIf { movie.metadata.posterUrl == null },
                    movie.localBackdropPath.takeIf { movie.metadata.backdropUrl == null },
                    movie.localLogoPath.takeIf { movie.metadata.logoUrl == null },
                )
                return mapperFor(session, artPaths).movieDetails(movie)
            }
        }

        // Check series (and lazily enrich episode metadata via TMDB if configured)
        index.libraries.values.forEach { lib ->
            lib.series.firstOrNull { it.id == itemId }?.let { series ->
                return buildSeriesDetails(session, lib, series, index)
            }
        }

        // Check individual episode IDs (e.g., if details requested on an episode ref)
        index.libraries.values.forEach { lib ->
            lib.series.firstOrNull { series -> series.episodes.any { it.id == itemId } }?.let { series ->
                return buildSeriesDetails(session, lib, series, index)
            }
        }

        throw ServerException(ServerFailure.NOT_FOUND, "SMB item $itemId not found")
    }

    /**
     * Lightweight cache-only details lookup used by Home Hero preview enrichment.
     * Never triggers cold SMB indexing, never performs TMDB episode enrichment or disk writes,
     * and never loads indexes of other SMB connections into heap.
     */
    internal suspend fun detailsFromCacheOnly(
        session: ServerSession,
        itemId: String,
    ): ServerItemDetails? {
        if (!transport.isSupported) return null
        val index = synchronized(lock) { memoryIndexes[session.connection.id] } ?: return null
        index.libraries.values.forEach { lib ->
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                return mapperFor(session).movieDetails(movie)
            }
            lib.series.firstOrNull { it.id == itemId }?.let { series ->
                return mapperFor(session).seriesDetails(series)
            }
        }
        return null
    }

    /**
     * Drops in-RAM SMB indexes to relieve heap pressure (e.g. Android onTrimMemory/onLowMemory).
     * Lightweight summaries remain in RAM and indexes reload lazily from disk on demand.
     */
    fun evictMemoryIndexes() {
        synchronized(lock) {
            memoryIndexes.clear()
        }
    }

    internal fun memoryIndexCountForTest(): Int = synchronized(lock) {
        memoryIndexes.size
    }

    /**
     * Resolves a stateless loopback artwork URL for `(connectionId, relativePath)` using the
     * active transport's current loopback port & session token. Used by [SmbArtworkInterceptor]
     * so persisted local artwork URLs survive app restarts.
     */
    internal fun resolveArtworkUrl(connectionId: String, relativePath: String): String? {
        if (!transport.isSupported) return null
        val session = ServerRepository.session(connectionId) ?: return null
        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull() ?: return null
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return null
        return runCatching {
            transport.buildArtworkUrl(connectionId, location, credentials, relativePath)
        }.getOrNull()
    }

    /**
     * Returns `(indexedAtEpochMs, libraryId -> itemCount)` for Tailnet host manifests without
     * decoding the full SMB index JSON from disk when the index is not already warm in memory.
     */
    internal fun manifestMetadataWithoutDiskDecode(connectionId: String): Pair<Long, Map<String, Int>>? {
        synchronized(lock) { memoryIndexes[connectionId] }?.let { index ->
            val counts = index.libraries.mapValues { (_, lib) -> lib.movies.size + lib.series.size }
            return index.indexedAtEpochMs to counts
        }
        if (useStreamingIndexRead) {
            val sidecar = runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                .getOrNull()
                ?.takeIf { it.version == SMB_INDEX_VERSION }
            if (sidecar != null) {
                return sidecar.indexedAtEpochMs to sidecar.libraryItemCounts
            }
        }
        val summary = _summaries.value[connectionId]
        return if (summary != null) {
            (summary.indexedAtEpochMs ?: 0L) to emptyMap()
        } else {
            null
        }
    }

    private suspend fun buildSeriesDetails(
        session: ServerSession,
        library: SmbIndexedLibrary,
        series: SmbIndexedSeries,
        index: SmbConnectionIndex,
    ): ServerItemDetails {
        val enriched = enrichSeriesEpisodesIfNeeded(session, library, series)
        val artPaths = listOfNotNull(
            enriched.localPosterPath.takeIf { enriched.metadata.posterUrl == null },
            enriched.localBackdropPath.takeIf { enriched.metadata.backdropUrl == null },
            enriched.localLogoPath.takeIf { enriched.metadata.logoUrl == null },
        )
        val baseDetails = mapperFor(session, artPaths).seriesDetails(enriched)

        val primaryIds = enriched.externalIds
        val primaryTitle = enriched.displayTitle
        val primaryYear = enriched.displayYear
        val combinedSeasons = enriched.episodes.mapTo(mutableSetOf()) { it.season }

        val episodeByKey = linkedMapOf<Pair<Int?, Int?>, MetaVideo>()
        fun absorbVideos(videos: List<MetaVideo>) {
            for (video in videos) {
                val key = video.season to video.episode
                val existing = episodeByKey[key]
                if (existing == null || (!existing.available && video.available)) {
                    episodeByKey[key] = video
                }
            }
        }
        absorbVideos(baseDetails.meta.videos)

        // Unite matching series seasons spread across other selected libraries of this SMB connection.
        val selectedLibIds = session.connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
        val otherLibsOnConnection = index.libraries.values.filter { otherLib ->
            otherLib.libraryId != library.libraryId &&
                (selectedLibIds.isEmpty() || otherLib.libraryId in selectedLibIds) &&
                otherLib.kind != ServerMediaKind.MOVIE
        }
        for (otherLib in otherLibsOnConnection) {
            for (otherShow in otherLib.series) {
                val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                if (!smbSeriesCanMerge(
                        aIds = primaryIds,
                        aTitle = primaryTitle,
                        aYear = primaryYear,
                        aSeasons = combinedSeasons,
                        bIds = otherShow.externalIds,
                        bTitle = otherShow.displayTitle,
                        bYear = otherShow.displayYear,
                        bSeasons = otherSeasons,
                    )
                ) {
                    continue
                }
                val otherEnriched = enrichSeriesEpisodesIfNeeded(session, otherLib, otherShow)
                val otherMapper = mapperFor(session)
                absorbVideos(otherEnriched.episodes.map(otherMapper::episodeVideo))
                combinedSeasons += otherSeasons
            }
        }

        // Unite matching series seasons spread across other enabled SMB connections/shares using cached indexes.
        val otherConnections = ServerRepository.enabledConnections().filter {
            it.providerId == ID && it.id != session.connection.id
        }
        for (otherConn in otherConnections) {
            val otherIndex = synchronized(lock) { memoryIndexes[otherConn.id] }
                ?: loadIndexFromCache(otherConn.id)
                ?: continue
            val otherSelectedIds = otherConn.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val otherLibs = if (otherSelectedIds.isNotEmpty()) {
                otherIndex.libraries.filterKeys { it in otherSelectedIds }.values
            } else {
                otherIndex.libraries.values
            }
            val otherMapper = SmbMapper(otherConn.id)
            for (otherLib in otherLibs) {
                if (otherLib.kind == ServerMediaKind.MOVIE) continue
                for (otherShow in otherLib.series) {
                    val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                    if (!smbSeriesCanMerge(
                            aIds = primaryIds,
                            aTitle = primaryTitle,
                            aYear = primaryYear,
                            aSeasons = combinedSeasons,
                            bIds = otherShow.externalIds,
                            bTitle = otherShow.displayTitle,
                            bYear = otherShow.displayYear,
                            bSeasons = otherSeasons,
                        )
                    ) {
                        continue
                    }
                    absorbVideos(otherShow.episodes.map(otherMapper::episodeVideo))
                    combinedSeasons += otherSeasons
                }
            }
        }

        val mergedVideos = episodeByKey.values.sortedWith(
            compareBy<MetaVideo>({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }),
        )
        return if (mergedVideos == baseDetails.meta.videos) {
            baseDetails
        } else {
            baseDetails.copy(meta = baseDetails.meta.copy(videos = mergedVideos))
        }
    }

    override suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate> {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val mapper = mapperFor(session)

        index.libraries.values.forEach { lib ->
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                return mapper.candidates(movie.id, movie.files)
            }
            lib.series.forEach { series ->
                series.episodes.firstOrNull { it.id == itemId }?.let { episode ->
                    return mapper.candidates(episode.id, episode.files)
                }
            }
        }

        throw ServerException(ServerFailure.NOT_FOUND, "No playable SMB files for $itemId")
    }

    override suspend fun fileDetails(
        session: ServerSession,
        itemId: String,
        season: Int?,
        episode: Int?,
    ): ServerItemFileDetails? = withContext(ioDispatcher) {
        val index = cachedIndexOrLoad(session.connection.id) ?: return@withContext null
        val shareUrl = runCatching { SmbLocation.parse(session.connection.address).location.canonicalUrl }
            .getOrDefault(session.connection.address)
        val selectedIds = activeSelectedLibraryIds(session.connection)
        val librariesToScan = if (!selectedIds.isNullOrEmpty()) {
            val selected = index.libraries.filterKeys { it in selectedIds }.values
            selected.ifEmpty { index.libraries.values }
        } else {
            index.libraries.values
        }

        // 1. Movie match
        for (lib in librariesToScan) {
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                val files = movie.files.map { file -> file.toDetailEntry() }
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = movie.displayTitle,
                    parsedTitle = movie.parsedTitle,
                    parsedYear = movie.parsedYear,
                    externalIds = movie.externalIds.toTrackingExternalIds(),
                    tmdbMatched = movie.metadata.tmdbEnriched || movie.externalIds.tmdb != null,
                    localArtworkPaths = listOfNotNull(
                        movie.localPosterPath?.let { "Poster: $it" },
                        movie.localBackdropPath?.let { "Backdrop: $it" },
                        movie.localLogoPath?.let { "Logo: $it" },
                    ),
                    files = files,
                )
            }
        }

        // 2. Series match (aggregate merged series across libraries in this connection without any SMB network I/O)
        for (lib in librariesToScan) {
            lib.series.firstOrNull { it.id == itemId }?.let { primarySeries ->
                val matchedSeries = mutableListOf(lib to primarySeries)
                val combinedSeasons = primarySeries.episodes.mapTo(mutableSetOf()) { it.season }
                var combinedIds = primarySeries.externalIds
                for (otherLib in librariesToScan) {
                    if (otherLib.kind == ServerMediaKind.MOVIE) continue
                    for (otherShow in otherLib.series) {
                        if (otherShow.id == primarySeries.id && otherLib.libraryId == lib.libraryId) continue
                        val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                        if (smbSeriesCanMerge(
                                aIds = combinedIds,
                                aTitle = primarySeries.displayTitle,
                                aYear = primarySeries.displayYear,
                                aSeasons = combinedSeasons,
                                bIds = otherShow.externalIds,
                                bTitle = otherShow.displayTitle,
                                bYear = otherShow.displayYear,
                                bSeasons = otherSeasons,
                            )
                        ) {
                            matchedSeries += otherLib to otherShow
                            combinedIds = combinedIds.mergeMissing(otherShow.externalIds)
                            combinedSeasons += otherSeasons
                        }
                    }
                }
                val episodeEntries = linkedMapOf<String, ServerFileDetailEntry>()
                matchedSeries
                    .flatMap { (_, show) -> show.episodes }
                    .filter { ep ->
                        (season == null || ep.season == season) &&
                            (episode == null || ep.episode == episode)
                    }
                    .sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode })
                    .forEach { ep ->
                        ep.files.forEach { file ->
                            val key = "${ep.season}:${ep.episode}:${normalizeSmbRelativePath(file.relativePath).lowercase()}"
                            if (key !in episodeEntries) {
                                episodeEntries[key] = file.toDetailEntry(
                                    season = ep.season,
                                    episode = ep.episode,
                                    episodeTitle = ep.title,
                                )
                            }
                        }
                    }
                val files = episodeEntries.values.toList()
                val libNames = matchedSeries.map { it.first.name }.distinct().joinToString(" · ")
                val localArt = buildList {
                    matchedSeries.firstNotNullOfOrNull { it.second.localPosterPath }?.let { add("Poster: $it") }
                    matchedSeries.firstNotNullOfOrNull { it.second.localBackdropPath }?.let { add("Backdrop: $it") }
                    matchedSeries.firstNotNullOfOrNull { it.second.localLogoPath }?.let { add("Logo: $it") }
                }
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = libNames.ifBlank { lib.name },
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = primarySeries.displayTitle,
                    parsedTitle = primarySeries.parsedTitle,
                    parsedYear = primarySeries.parsedYear,
                    externalIds = combinedIds.toTrackingExternalIds(),
                    tmdbMatched = matchedSeries.any { it.second.metadata.tmdbEnriched } || combinedIds.tmdb != null,
                    localArtworkPaths = localArt,
                    files = files,
                )
            }
        }

        // 3. Direct episode ID match
        for (lib in librariesToScan) {
            for (series in lib.series) {
                val matchedEpisode = series.episodes.firstOrNull { it.id == itemId } ?: continue
                val files = matchedEpisode.files.map { file ->
                    file.toDetailEntry(
                        season = matchedEpisode.season,
                        episode = matchedEpisode.episode,
                        episodeTitle = matchedEpisode.title,
                    )
                }
                return@withContext ServerItemFileDetails(
                    serverName = session.connection.name,
                    providerName = displayName,
                    shareOrServerUrl = shareUrl,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                    folderPaths = extractFolderPaths(files.map { it.relativePath }),
                    displayTitle = series.displayTitle,
                    parsedTitle = series.parsedTitle,
                    parsedYear = series.parsedYear,
                    externalIds = series.externalIds.toTrackingExternalIds(),
                    tmdbMatched = series.metadata.tmdbEnriched || series.externalIds.tmdb != null,
                    localArtworkPaths = listOfNotNull(
                        series.localPosterPath?.let { "Poster: $it" },
                        series.localBackdropPath?.let { "Backdrop: $it" },
                        series.localLogoPath?.let { "Logo: $it" },
                    ),
                    files = files,
                )
            }
        }
        null
    }

    internal fun fileDetailsForBrowseItem(
        connectionId: String,
        item: SmbBrowseItem,
    ): ServerItemFileDetails {
        val connection = ServerRepository.connection(connectionId)
        val shareUrl = connection?.address?.let { raw ->
            runCatching { SmbLocation.parse(raw).location.canonicalUrl }.getOrDefault(raw)
        }.orEmpty()
        val normalizedPath = normalizeSmbRelativePath(item.relativePath)
        val parsed = if (!item.isDirectory) {
            SmbFilenameParser.parseMediaFile(normalizedPath, ServerMediaKind.MIXED)
        } else {
            null
        }
        val qualityTags = if (parsed != null) {
            listOfNotNull(
                parsed.quality.resolution ?: item.resolution,
                parsed.quality.hdr ?: item.hdr,
                parsed.quality.source,
                parsed.quality.videoCodec,
                parsed.quality.audioCodec,
                parsed.quality.container.takeIf { it.isNotBlank() } ?: item.container,
                parsed.quality.edition,
            ).distinct()
        } else {
            listOfNotNull(item.resolution, item.hdr, item.container)
        }
        val folderPath = if (item.isDirectory) {
            normalizedPath
        } else {
            normalizedPath.substringBeforeLast('/', "")
        }
        return ServerItemFileDetails(
            serverName = connection?.name ?: "SMB",
            providerName = displayName,
            shareOrServerUrl = shareUrl,
            libraryName = "Unindexed folder",
            folderPaths = listOf(folderPath.ifBlank { "/" }),
            displayTitle = item.parsedTitle.ifBlank { item.name },
            parsedTitle = parsed?.title ?: item.parsedTitle,
            parsedYear = parsed?.year,
            externalIds = parsed?.externalIds?.toTrackingExternalIds() ?: com.nuvio.app.features.tracking.TrackingExternalIds(),
            tmdbMatched = null,
            files = if (item.isDirectory) {
                emptyList()
            } else {
                listOf(
                    ServerFileDetailEntry(
                        fileName = item.name,
                        relativePath = normalizedPath,
                        sizeBytes = item.sizeBytes.takeIf { it > 0L },
                        lastModifiedEpochMs = item.lastModifiedEpochMs.takeIf { it > 0L },
                        qualityTags = qualityTags,
                        season = parsed?.season,
                        episode = parsed?.episode,
                        episodeTitle = parsed?.episodeTitle,
                    ),
                )
            },
            note = if (item.isDirectory) "Directory inside unindexed browse-only SMB folder" else null,
        )
    }

    private fun SmbMediaFile.toDetailEntry(
        season: Int? = null,
        episode: Int? = null,
        episodeTitle: String? = null,
    ): ServerFileDetailEntry = ServerFileDetailEntry(
        fileName = fileName,
        relativePath = normalizeSmbRelativePath(relativePath),
        sizeBytes = sizeBytes.takeIf { it > 0L },
        lastModifiedEpochMs = lastModifiedEpochMs.takeIf { it > 0L },
        qualityTags = listOfNotNull(
            resolution,
            hdr,
            source,
            videoCodec,
            audioCodec,
            container.takeIf { it.isNotBlank() },
            edition,
        ),
        season = season,
        episode = episode,
        episodeTitle = episodeTitle,
        sidecarSubtitles = subtitles.map { sub -> "${sub.label} (${sub.fileName})" },
    )

    private fun extractFolderPaths(relativePaths: List<String>): List<String> =
        relativePaths.map { path ->
            val norm = normalizeSmbRelativePath(path)
            if ('/' in norm) norm.substringBeforeLast('/') else "/"
        }.distinct().sorted()

    override suspend fun preparePlayback(
        session: ServerSession,
        request: ServerPlaybackRequest,
    ): ServerPlaybackSession {
        requireSupported()
        if (!request.capabilities.allowDirectPlay) {
            throw ServerException(ServerFailure.UNSUPPORTED, "Direct play only")
        }
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val itemId = request.target.item.itemId
        val mediaFile = findMediaFile(index, itemId, request.target.mediaSourceId)
            ?: throw ServerException(ServerFailure.NOT_FOUND, "SMB file not found for $itemId")

        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        val connectionId = session.connection.id

        val videoHandle = transport.openStreamUrl(
            connectionId = connectionId,
            location = location,
            credentials = credentials,
            relativePath = mediaFile.relativePath,
            fileName = mediaFile.fileName,
            sizeBytes = mediaFile.sizeBytes.takeIf { it > 0L },
        )

        val registeredTokens = mutableListOf(videoHandle.token)
        val subtitles = mediaFile.subtitles.mapNotNull { sub ->
            runCatching {
                val handle = transport.openStreamUrl(
                    connectionId = connectionId,
                    location = location,
                    credentials = credentials,
                    relativePath = sub.relativePath,
                    fileName = sub.fileName,
                    sizeBytes = null,
                )
                registeredTokens += handle.token
                StreamSubtitle(
                    url = handle.url,
                    language = sub.language,
                    name = sub.label,
                )
            }.getOrNull()
        }

        synchronized(lock) {
            playbackTokens[videoHandle.token] = connectionId to registeredTokens
        }

        return ServerPlaybackSession(
            target = request.target,
            mediaSourceId = mediaFile.relativePath,
            url = videoHandle.url,
            headers = emptyMap(),
            subtitles = subtitles,
            playSessionId = videoHandle.token,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
    }

    override suspend fun report(
        session: ServerSession,
        playback: ServerPlaybackSession,
        event: ServerPlaybackEvent,
    ) {
        if (event.type == ServerPlaybackEventType.STOP) {
            val sessionId = playback.playSessionId ?: return
            val tokens = synchronized(lock) { playbackTokens.remove(sessionId)?.second }.orEmpty()
            if (tokens.isNotEmpty() && transportLazy.isInitialized()) {
                tokens.forEach(transportLazy.value::releaseStream)
            }
        }
    }

    override suspend fun search(
        session: ServerSession,
        kind: ServerMediaKind,
        libraries: List<ServerLibrary>,
        query: String,
        limit: Int,
    ): List<ServerTitle> {
        requireSupported()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val normQuery = SmbFilenameParser.normalizeTitleKey(trimmed)
        if (normQuery.isEmpty()) return emptyList()
        val queryTokens = normQuery.split(' ').filter { it.isNotEmpty() }

        val scored = mutableListOf<Pair<Int, PageItem>>()
        for (library in libraries) {
            val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
            if (kind == ServerMediaKind.MOVIE || kind == ServerMediaKind.MIXED) {
                for (movie in indexed.movies) {
                    val score = scoreSearchMatch(
                        normQuery = normQuery,
                        queryTokens = queryTokens,
                        title = movie.displayTitle,
                        originalTitle = movie.metadata.originalTitle,
                        parsedTitle = movie.parsedTitle,
                        year = movie.displayYear,
                    )
                    if (score > 0) scored += score to PageItem.Movie(movie)
                }
            }
            if (kind == ServerMediaKind.SERIES || kind == ServerMediaKind.MIXED) {
                for (series in indexed.series) {
                    val score = scoreSearchMatch(
                        normQuery = normQuery,
                        queryTokens = queryTokens,
                        title = series.displayTitle,
                        originalTitle = series.metadata.originalTitle,
                        parsedTitle = series.parsedTitle,
                        year = series.displayYear,
                    )
                    if (score > 0) scored += score to PageItem.Series(series)
                }
            }
        }

        val sortedScored = scored
            .sortedWith(compareByDescending<Pair<Int, PageItem>> { it.first }.thenBy { it.second.sortName })
        val dedupedItems = mutableListOf<PageItem>()
        val seenSeries = ArrayList<SmbIndexedSeries>()
        val seenSeriesSeasons = ArrayList<Set<Int>>()
        val seenByTmdb = HashMap<Long, MutableList<Int>>()
        val seenByTvdb = HashMap<Long, MutableList<Int>>()
        val seenByImdb = HashMap<String, MutableList<Int>>()
        val seenByTitle = HashMap<String, MutableList<Int>>()
        val seenIds = mutableSetOf<String>()
        val maxResults = limit.coerceAtLeast(1)
        for ((_, item) in sortedScored) {
            if (dedupedItems.size >= maxResults) break
            if (!seenIds.add(item.id)) continue
            when (item) {
                is PageItem.Movie -> dedupedItems += item
                is PageItem.Series -> {
                    val s = item.series
                    val itemSeasons = s.episodes.mapTo(mutableSetOf()) { it.season }
                    val normTitle = SmbFilenameParser.normalizeSeriesTitleKey(s.displayTitle)
                    var alreadyMerged = false
                    fun checkCandidates(candidates: List<Int>?) {
                        if (alreadyMerged || candidates == null) return
                        for (idx in candidates) {
                            val existing = seenSeries[idx]
                            if (smbSeriesCanMerge(
                                    aIds = existing.externalIds,
                                    aTitle = existing.displayTitle,
                                    aYear = existing.displayYear,
                                    aSeasons = seenSeriesSeasons[idx],
                                    bIds = s.externalIds,
                                    bTitle = s.displayTitle,
                                    bYear = s.displayYear,
                                    bSeasons = itemSeasons,
                                )
                            ) {
                                alreadyMerged = true
                                return
                            }
                        }
                    }
                    s.externalIds.tmdb?.let { checkCandidates(seenByTmdb[it]) }
                    s.externalIds.tvdb?.let { checkCandidates(seenByTvdb[it]) }
                    s.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { checkCandidates(seenByImdb[it]) }
                    if (normTitle.isNotEmpty()) checkCandidates(seenByTitle[normTitle])
                    if (!alreadyMerged) {
                        val newIdx = seenSeries.size
                        seenSeries += s
                        seenSeriesSeasons += itemSeasons
                        s.externalIds.tmdb?.let { seenByTmdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        s.externalIds.tvdb?.let { seenByTvdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        s.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { seenByImdb.getOrPut(it) { mutableListOf() }.add(newIdx) }
                        if (normTitle.isNotEmpty()) seenByTitle.getOrPut(normTitle) { mutableListOf() }.add(newIdx)
                        dedupedItems += item
                    }
                }
            }
        }
        val topItems = dedupedItems

        val artPaths = buildList {
            topItems.forEach { item ->
                when (item) {
                    is PageItem.Movie -> {
                        if (item.movie.metadata.posterUrl == null) item.movie.localPosterPath?.let(::add)
                        if (item.movie.metadata.backdropUrl == null) item.movie.localBackdropPath?.let(::add)
                        if (item.movie.metadata.logoUrl == null) item.movie.localLogoPath?.let(::add)
                    }
                    is PageItem.Series -> {
                        if (item.series.metadata.posterUrl == null) item.series.localPosterPath?.let(::add)
                        if (item.series.metadata.backdropUrl == null) item.series.localBackdropPath?.let(::add)
                        if (item.series.metadata.logoUrl == null) item.series.localLogoPath?.let(::add)
                    }
                }
            }
        }
        val mapper = mapperFor(session, artPaths)
        return topItems.map { item ->
            when (item) {
                is PageItem.Movie -> mapper.movieTitle(item.movie)
                is PageItem.Series -> mapper.seriesTitle(item.series)
            }
        }
    }

    override suspend fun externalIdIndex(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerIndexEntry> {
        requireSupported()
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        val entries = buildList {
            indexed.movies.forEach { movie ->
                val ids = movie.externalIds.toTrackingExternalIds()
                if (ids.hasAny) {
                    add(ServerIndexEntry(itemId = movie.id, ids = ids, year = movie.displayYear))
                }
            }
            indexed.series.forEach { series ->
                val ids = series.externalIds.toTrackingExternalIds()
                if (ids.hasAny) {
                    add(ServerIndexEntry(itemId = series.id, ids = ids, year = series.displayYear))
                }
            }
        }
        val safeStart = start.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val slice = if (safeStart >= entries.size) {
            emptyList()
        } else {
            entries.subList(safeStart, (safeStart + safeLimit).coerceAtMost(entries.size))
        }
        return ServerPage(items = slice, totalCount = entries.size)
    }

    override suspend fun lookupTitle(
        session: ServerSession,
        library: ServerLibrary,
        query: ServerTitleQuery,
    ): List<ServerIndexEntry>? {
        requireSupported()
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
        val results = mutableListOf<ServerIndexEntry>()

        fun consider(
            itemId: String,
            displayTitle: String,
            originalTitle: String?,
            parsedTitle: String,
            year: Int?,
            ids: SmbExternalIds,
        ) {
            val trackingIds = ids.toTrackingExternalIds()
            val idMatch = (query.ids.imdb != null && trackingIds.imdb.equals(query.ids.imdb, ignoreCase = true)) ||
                (query.ids.tmdb != null && trackingIds.tmdb == query.ids.tmdb) ||
                (query.ids.tvdb != null && trackingIds.tvdb == query.ids.tvdb)

            if (idMatch) {
                results += ServerIndexEntry(itemId = itemId, ids = trackingIds, year = year)
                return
            }

            // Fallback: title + year match for un-enriched local files (attach query IDs so verifiedTitleMatches accepts them)
            if (!trackingIds.hasAny && !query.name.isNullOrBlank()) {
                val targetNames = listOfNotNull(query.name, query.originalName)
                    .map(SmbFilenameParser::normalizeTitleKey)
                    .filter { it.isNotEmpty() }
                val localNames = listOfNotNull(displayTitle, originalTitle, parsedTitle)
                    .map(SmbFilenameParser::normalizeTitleKey)
                    .filter { it.isNotEmpty() }
                val nameMatches = targetNames.any { it in localNames }
                val yearCompatible = query.year == null || year == null || abs(query.year - year) <= 1
                if (nameMatches && yearCompatible) {
                    results += ServerIndexEntry(itemId = itemId, ids = query.ids, year = year)
                }
            }
        }

        indexed.movies.forEach { m ->
            consider(m.id, m.displayTitle, m.metadata.originalTitle, m.parsedTitle, m.displayYear, m.externalIds)
        }
        indexed.series.forEach { s ->
            consider(s.id, s.displayTitle, s.metadata.originalTitle, s.parsedTitle, s.displayYear, s.externalIds)
        }
        return results
    }

    override suspend fun findEpisode(
        session: ServerSession,
        seriesItemId: String,
        season: Int,
        episode: Int,
    ): ServerEpisode? {
        requireSupported()
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
        val primarySeries = index.libraries.values
            .flatMap { it.series }
            .firstOrNull { it.id == seriesItemId }
            ?: return null
        primarySeries.episodes.firstOrNull { it.matchesEpisode(season, episode) }?.let { ep ->
            return ServerEpisode(itemId = ep.id, premiereDate = ep.airDate)
        }

        val primarySeasons = primarySeries.episodes.mapTo(mutableSetOf()) { it.season }
        val selectedLibIds = session.connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
        val candidateLibs = index.libraries.values.filter { lib ->
            (selectedLibIds.isEmpty() || lib.libraryId in selectedLibIds) &&
                lib.kind != ServerMediaKind.MOVIE
        }
        for (otherLib in candidateLibs) {
            for (otherShow in otherLib.series) {
                if (otherShow.id == primarySeries.id) continue
                val otherSeasons = otherShow.episodes.mapTo(mutableSetOf()) { it.season }
                if (!smbSeriesCanMerge(
                        aIds = primarySeries.externalIds,
                        aTitle = primarySeries.displayTitle,
                        aYear = primarySeries.displayYear,
                        aSeasons = primarySeasons,
                        bIds = otherShow.externalIds,
                        bTitle = otherShow.displayTitle,
                        bYear = otherShow.displayYear,
                        bSeasons = otherSeasons,
                    )
                ) {
                    continue
                }
                otherShow.episodes.firstOrNull { it.matchesEpisode(season, episode) }?.let { ep ->
                    return ServerEpisode(itemId = ep.id, premiereDate = ep.airDate)
                }
            }
        }
        return null
    }

    override suspend fun signOut(session: ServerSession) {
        clearConnectionLocalState(session.connection.id)
    }

    fun clearConnectionLocalState(connectionId: String) {
        if (transportLazy.isInitialized()) {
            transportLazy.value.releaseConnectionStreams(connectionId)
        }
        synchronized(lock) {
            connectionGenerations[connectionId] = (connectionGenerations[connectionId] ?: 0L) + 1L
            connectionAuthFingerprints.remove(connectionId)
            memoryIndexes.remove(connectionId)
            syncedSavedConnections.remove(connectionId)
            playbackTokens.entries.removeAll { it.value.first == connectionId }
            localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
        }
        runCatching { indexStorageWrite(connectionId, null) }
        removeSavedItems(connectionId)
        _progress.update { it - connectionId }
        _summaries.update { it - connectionId }
        _indexFailures.update { it - connectionId }
        TailnetPlatformService.onLocalSmbChanged()
    }

    fun clearAllLocalState() {
        val (connectionIds, tokensToRelease) = synchronized(lock) {
            val ids = (connectionGenerations.keys + memoryIndexes.keys + connectionAuthFingerprints.keys).toSet()
            ids.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
            }
            connectionAuthFingerprints.clear()
            memoryIndexes.clear()
            syncedSavedConnections.clear()
            val tokens = playbackTokens.values.flatMap { it.second }
            playbackTokens.clear()
            localArtUrls.clear()
            ids to tokens
        }
        if (transportLazy.isInitialized()) {
            connectionIds.forEach(transportLazy.value::releaseConnectionStreams)
            tokensToRelease.forEach(transportLazy.value::releaseStream)
        }
        runCatching { indexStorageClear() }
        _progress.value = emptyMap()
        _summaries.value = emptyMap()
        _indexFailures.value = emptyMap()
        TailnetPlatformService.onLocalSmbChanged()
    }

    /**
     * Clears cached SMB indexes from memory and disk while keeping SMB server connections and
     * saved media server configuration intact.
     */
    fun clearCachedIndexes(): Int {
        val (connectionIds, hadIndexes) = synchronized(lock) {
            val ids = (connectionGenerations.keys + memoryIndexes.keys).toSet()
            val count = memoryIndexes.size.coerceAtLeast(_summaries.value.size)
            ids.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
            }
            memoryIndexes.clear()
            syncedSavedConnections.clear()
            localArtUrls.clear()
            ids to count
        }
        if (transportLazy.isInitialized()) {
            connectionIds.forEach(transportLazy.value::releaseConnectionStreams)
        }
        runCatching { indexStorageClear() }
        _summaries.value = emptyMap()
        ServerRepository.notifyIndexUpdated()
        return hadIndexes
    }

    /**
     * Cleans stale SMB caches (removed/disabled connections and unselected/browse-only libraries) and
     * performs a lightweight file-existence verification on cached items without triggering a full
     * SMB re-walk or TMDB enrichment (safe on 2 GB RAM devices).
     */
    suspend fun cleanStaleData(activeConnections: List<ServerConnection>): Int = withContext(workDispatcher) {
        val enabledSmbConnections = activeConnections.filter { it.enabled && it.providerId == ID }
        val activeIds = enabledSmbConnections.mapTo(mutableSetOf()) { it.id }

        val staleConnectionIds = synchronized(lock) {
            val allKnown = (connectionGenerations.keys + memoryIndexes.keys + _summaries.value.keys).toSet()
            val stale = allKnown - activeIds
            stale.forEach { id ->
                connectionGenerations[id] = (connectionGenerations[id] ?: 0L) + 1L
                connectionAuthFingerprints.remove(id)
                memoryIndexes.remove(id)
                syncedSavedConnections.remove(id)
                localArtUrls.keys.removeAll { it.startsWith("$id|") }
            }
            stale
        }
        staleConnectionIds.forEach { id ->
            if (transportLazy.isInitialized()) {
                transportLazy.value.releaseConnectionStreams(id)
            }
            withContext(ioDispatcher) {
                runCatching { indexStorageWrite(id, null) }
                if (useStreamingIndexWrite) {
                    runCatching { SmbIndexStorage.writeSummary(id, null, json) }
                }
            }
            _summaries.update { it - id }
        }

        var cleanedCount = staleConnectionIds.size
        if (!transport.isSupported) return@withContext cleanedCount

        for (connection in enabledSmbConnections) {
            val session = ServerRepository.session(connection.id) ?: continue
            val selectedIds = activeSelectedLibraryIds(connection)
            val mutex = mutexFor(connection.id)
            mutex.withLock {
                val existing = cachedIndexOrLoad(connection.id) ?: return@withLock
                val staleLibKeys = if (selectedIds != null) {
                    existing.libraries.keys - selectedIds
                } else {
                    emptySet()
                }
                var working = if (staleLibKeys.isNotEmpty()) {
                    cleanedCount += staleLibKeys.size
                    existing.copy(libraries = existing.libraries.filterKeys { it in selectedIds!! })
                } else {
                    existing
                }
                var changed = staleLibKeys.isNotEmpty()

                if (working.libraries.isNotEmpty()) {
                    try {
                        val (verified, removedFiles) = pruneMissingFilesFromCachedIndex(session, working)
                        if (removedFiles > 0) {
                            working = verified
                            changed = true
                            cleanedCount += removedFiles
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Throwable) {
                        // Keep valid cached items if the share is temporarily offline during Clean.
                        log.w(err) { "Skipping live SMB clean for offline share ${connection.id}" }
                        AppDiagnostics.recordError(
                            "SmbProvider",
                            "Clean skipped offline SMB share ${connection.name}: ${err.message}",
                            err,
                        )
                    }
                }

                if (changed) {
                    saveIndex(connection.id, working, selectedIds)
                    syncIndexToSavedIfEnabled(session, working)
                }
            }
        }
        cleanedCount
    }

    private suspend fun pruneMissingFilesFromCachedIndex(
        session: ServerSession,
        index: SmbConnectionIndex,
    ): Pair<SmbConnectionIndex, Int> {
        val location = SmbLocation.parse(session.connection.address).location
        val credentials = SmbCredentials.decode(session.token)
        var totalRemoved = 0
        val nextLibraries = linkedMapOf<String, SmbIndexedLibrary>()

        for ((libId, lib) in index.libraries) {
            val libRoot = normalizeSmbRelativePath(libId)
            // First confirm the library root is reachable; if offline/auth fails, rethrow so we keep valid cache.
            val rootEntries = transport.listDirectory(location, credentials, libRoot)

            val allParentDirs = linkedSetOf<String>()
            lib.movies.forEach { m ->
                m.files.forEach { f ->
                    allParentDirs += normalizeSmbRelativePath(f.relativePath).substringBeforeLast('/', "")
                }
            }
            lib.series.forEach { s ->
                s.episodes.forEach { ep ->
                    ep.files.forEach { f ->
                        allParentDirs += normalizeSmbRelativePath(f.relativePath).substringBeforeLast('/', "")
                    }
                }
            }

            // Fixed 2-worker index loop over cached parent directories (no coroutine fan-out on 2 GB RAM).
            val existingPathsByDir = HashMap<String, Set<String>>(allParentDirs.size)
            if (libRoot in allParentDirs) {
                existingPathsByDir[libRoot] = rootEntries
                    .asSequence()
                    .filterNot { it.isDirectory }
                    .map { normalizeSmbRelativePath(it.relativePath).lowercase() }
                    .toSet()
            }
            val dirsList = allParentDirs.filter { it != libRoot }
            if (dirsList.isNotEmpty()) {
                val dirResultsLock = SynchronizedObject()
                val nextDirIndex = atomic(0)
                val workerCount = minOf(CLEAN_DIR_WORKERS, dirsList.size)
                coroutineScope {
                    repeat(workerCount) {
                        launch {
                            while (true) {
                                val idx = nextDirIndex.getAndIncrement()
                                if (idx >= dirsList.size) break
                                val dir = dirsList[idx]
                                val filePaths: Set<String>? = try {
                                    val entries = transport.listDirectory(location, credentials, dir)
                                    entries
                                        .asSequence()
                                        .filterNot { it.isDirectory }
                                        .map { normalizeSmbRelativePath(it.relativePath).lowercase() }
                                        .toSet()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (se: ServerException) {
                                    when (se.failure) {
                                        ServerFailure.UNREACHABLE, ServerFailure.AUTH_REQUIRED -> throw se
                                        // Directory itself was removed from the share.
                                        ServerFailure.NOT_FOUND -> emptySet()
                                        // Transient/permission error: preserve cached items in this folder rather than wiping them.
                                        else -> null
                                    }
                                }
                                if (filePaths != null) {
                                    synchronized(dirResultsLock) {
                                        existingPathsByDir[dir] = filePaths
                                    }
                                }
                            }
                        }
                    }
                }
            }

            fun fileStillExists(file: SmbMediaFile): Boolean {
                val norm = normalizeSmbRelativePath(file.relativePath)
                val parent = norm.substringBeforeLast('/', "")
                val present = existingPathsByDir[parent] ?: return true
                return norm.lowercase() in present
            }

            var libRemoved = 0
            val removedPaths = mutableSetOf<String>()
            val nextMovies = lib.movies.mapNotNull { movie ->
                if (movie.files.isEmpty()) return@mapNotNull movie
                val kept = movie.files.filter { file ->
                    val ok = fileStillExists(file)
                    if (!ok) {
                        libRemoved++
                        removedPaths += file.relativePath
                    }
                    ok
                }
                when {
                    kept.isEmpty() -> null
                    kept.size == movie.files.size -> movie
                    else -> movie.copy(files = kept)
                }
            }
            val nextSeries = lib.series.mapNotNull { show ->
                val nextEpisodes = show.episodes.mapNotNull { ep ->
                    if (ep.files.isEmpty()) return@mapNotNull ep
                    val kept = ep.files.filter { file ->
                        val ok = fileStillExists(file)
                        if (!ok) {
                            libRemoved++
                            removedPaths += file.relativePath
                        }
                        ok
                    }
                    when {
                        kept.isEmpty() -> null
                        kept.size == ep.files.size -> ep
                        else -> ep.copy(files = kept)
                    }
                }
                when {
                    nextEpisodes.isEmpty() -> null
                    nextEpisodes == show.episodes -> show
                    else -> show.copy(episodes = nextEpisodes)
                }
            }
            if (libRemoved > 0) {
                totalRemoved += libRemoved
                nextLibraries[libId] = lib.copy(
                    movies = nextMovies,
                    series = nextSeries,
                    fileFingerprints = lib.fileFingerprints - removedPaths,
                    indexedAtEpochMs = nowMs(),
                )
            } else {
                nextLibraries[libId] = lib
            }
        }

        return if (totalRemoved > 0) {
            index.copy(indexedAtEpochMs = nowMs(), libraries = nextLibraries) to totalRemoved
        } else {
            index to 0
        }
    }

    /**
     * Computes deduplicated SMB episode and file counts across [connections] so overlapping shares
     * or multiple connections pointing to the same physical disk/folder are never double-counted.
     */
    fun unifiedStatsFor(
        connections: List<ServerConnection>,
        savedConnectionIds: Set<String>,
    ): SmbIndexSummary {
        var summaryMovies = 0
        var summarySeries = 0
        var summaryEpisodes = 0
        var summaryFiles = 0
        var latestIndexedAt: Long? = null

        val smbConnections = connections.filter { it.enabled && it.providerId == ID && it.id in savedConnectionIds }
        val inMemoryEntries = mutableListOf<Pair<ServerConnection, SmbConnectionIndex>>()

        for (connection in smbConnections) {
            val index = synchronized(lock) { memoryIndexes[connection.id] }
            if (index == null) {
                val summary = _summaries.value[connection.id] ?: continue
                summaryMovies += summary.movieCount
                summarySeries += summary.seriesCount
                summaryEpisodes += summary.episodeCount
                summaryFiles += summary.fileCount
                summary.indexedAtEpochMs?.let { ts ->
                    if (latestIndexedAt == null || ts > latestIndexedAt!!) latestIndexedAt = ts
                }
            } else {
                inMemoryEntries += connection to index
            }
        }

        // Fast path: 0 or 1 in-memory SMB connection needs no cross-connection HashSet deduplication.
        if (inMemoryEntries.size <= 1) {
            inMemoryEntries.singleOrNull()?.let { (connection, index) ->
                val summary = _summaries.value[connection.id]
                    ?: index.summary(activeSelectedLibraryIds(connection))
                summaryMovies += summary.movieCount
                summarySeries += summary.seriesCount
                summaryEpisodes += summary.episodeCount
                summaryFiles += summary.fileCount
                val ts = summary.indexedAtEpochMs ?: index.indexedAtEpochMs.takeIf { it > 0L }
                if (ts != null && (latestIndexedAt == null || ts > latestIndexedAt!!)) {
                    latestIndexedAt = ts
                }
            }
            return SmbIndexSummary(
                movieCount = summaryMovies,
                seriesCount = summarySeries,
                episodeCount = summaryEpisodes,
                fileCount = summaryFiles,
                indexedAtEpochMs = latestIndexedAt,
            )
        }

        val seenMovies = mutableSetOf<String>()
        val seenSeries = mutableSetOf<String>()
        val seenEpisodes = mutableSetOf<String>()
        val seenFiles = mutableSetOf<String>()

        for ((connection, index) in inMemoryEntries) {
            val location = runCatching { SmbLocation.parse(connection.address).location }.getOrNull()
            val fileScopePrefix = if (location != null) {
                "${location.host.lowercase()}:${location.port}/${location.share.lowercase()}"
            } else {
                connection.id
            }
            fun canonicalFileKey(relativePath: String): String {
                val resolved = location?.resolveSharePath(relativePath) ?: normalizeSmbRelativePath(relativePath)
                return "$fileScopePrefix/${resolved.lowercase()}"
            }

            val selectedIds = activeSelectedLibraryIds(connection)
            val activeLibs = if (selectedIds != null) {
                index.libraries.filterKeys { it in selectedIds }.values
            } else {
                index.libraries.values
            }
            activeLibs.forEach { lib ->
                lib.movies.forEach { movie ->
                    seenMovies += smbContentDedupKey(movie.externalIds, movie.displayTitle, movie.displayYear)
                    if (movie.files.isEmpty()) {
                        seenFiles += "$fileScopePrefix|movie:${movie.id}"
                    } else {
                        movie.files.forEach { file -> seenFiles += canonicalFileKey(file.relativePath) }
                    }
                }
                lib.series.forEach { show ->
                    val showKey = smbSeriesDedupKey(show.externalIds, show.displayTitle)
                    seenSeries += showKey
                    show.episodes.forEach { ep ->
                        seenEpisodes += "$showKey|s${ep.season}e${ep.episode}"
                        if (ep.files.isEmpty()) {
                            seenFiles += "$fileScopePrefix|ep:${ep.id}"
                        } else {
                            ep.files.forEach { file -> seenFiles += canonicalFileKey(file.relativePath) }
                        }
                    }
                }
            }
            if (index.indexedAtEpochMs > 0L && (latestIndexedAt == null || index.indexedAtEpochMs > latestIndexedAt!!)) {
                latestIndexedAt = index.indexedAtEpochMs
            }
        }
        return SmbIndexSummary(
            movieCount = summaryMovies + seenMovies.size,
            seriesCount = summarySeries + seenSeries.size,
            episodeCount = summaryEpisodes + seenEpisodes.size,
            fileCount = summaryFiles + seenFiles.size,
            indexedAtEpochMs = latestIndexedAt,
        )
    }

    fun indexSummary(connectionId: String): SmbIndexSummary? {
        _summaries.value[connectionId]?.let { return it }
        synchronized(lock) { memoryIndexes[connectionId] }?.let { cached ->
            val summary = cached.summary(activeSelectedLibraryIds(ServerRepository.connection(connectionId)))
            _summaries.update { it + (connectionId to summary) }
            return summary
        }
        if (useStreamingIndexRead) {
            val sidecar = runCatching { SmbIndexStorage.readSummary(connectionId, json) }
                .getOrNull()
                ?.takeIf { it.version == SMB_INDEX_VERSION }
            if (sidecar != null) {
                val summary = sidecar.toSummary()
                _summaries.update { it + (connectionId to summary) }
                return summary
            }
        }
        val loaded = loadIndexFromCache(connectionId) ?: return null
        val selectedIds = activeSelectedLibraryIds(ServerRepository.connection(connectionId))
        val summary = loaded.summary(selectedIds)
        _summaries.update { it + (connectionId to summary) }
        return summary
    }

    fun isAutoAddToSavedEnabled(connectionId: String): Boolean {
        val rawToken = ServerRepository.tokenFor(connectionId) ?: return true
        return runCatching { SmbCredentials.decode(rawToken).autoAddToSaved }.getOrDefault(true)
    }

    suspend fun setAutoAddToSaved(connectionId: String, enabled: Boolean) {
        val connection = ServerRepository.connection(connectionId)
            ?: throw ServerException(ServerFailure.NOT_FOUND)
        val rawToken = ServerRepository.tokenFor(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val credentials = SmbCredentials.decode(rawToken)
        if (credentials.autoAddToSaved != enabled) {
            ServerRepository.store(connection, credentials.copy(autoAddToSaved = enabled).encode())
        }
        if (!enabled || !connection.enabled) {
            removeSavedItems(connectionId)
            return
        }
        val current = loadOrCreateIndex(connectionId)
        val selectedMissing = connection.selectedLibraries.any { it.id !in current.libraries }
        if (current.libraries.isEmpty() || selectedMissing) {
            reindex(connectionId)
        } else {
            val session = ServerRepository.session(connectionId) ?: return
            syncIndexToSavedIfEnabled(session, current)
        }
    }

    suspend fun onConnectionStateChanged(connectionId: String) {
        val connection = ServerRepository.connection(connectionId)
        val session = ServerRepository.session(connectionId)
        if (connection == null || !connection.enabled || session == null) {
            removeSavedItems(connectionId)
            return
        }
        mutexFor(connectionId).withLock {
            val latestConn = ServerRepository.connection(connectionId)
            val latestSession = ServerRepository.session(connectionId)
            if (latestConn == null || !latestConn.enabled || latestSession == null) {
                removeSavedItems(connectionId)
                return@withLock
            }
            val current = cachedIndexOrLoad(connectionId)
            val selectedIds = activeSelectedLibraryIds(latestConn)
            val pruned = if (current != null && selectedIds != null && current.libraries.keys.any { it !in selectedIds }) {
                current.copy(libraries = current.libraries.filterKeys { it in selectedIds }).also {
                    saveIndex(connectionId, it, selectedIds)
                }
            } else {
                current
            }
            if (pruned != null) {
                _summaries.update { it + (connectionId to pruned.summary(selectedIds)) }
            }
            val credentials = runCatching { SmbCredentials.decode(latestSession.token) }.getOrNull()
            if (credentials?.autoAddToSaved != true) {
                synchronized(lock) { syncedSavedConnections.remove(connectionId) }
                removeSavedItems(connectionId)
            } else if (pruned != null && pruned.libraries.isNotEmpty()) {
                syncIndexToSavedIfEnabled(latestSession, pruned)
            } else {
                removeSavedItems(connectionId)
            }
        }
    }

    suspend fun syncAllEnabledConnectionsToSaved(autoIndexMissing: Boolean = true) {
        if (!transport.isSupported) return
        val enabledSmb = ServerRepository.enabledConnections().filter { it.providerId == ID }
        for (connection in enabledSmb) {
            val session = ServerRepository.session(connection.id) ?: continue
            val current = loadOrCreateIndex(connection.id)
            val selectedIds = activeSelectedLibraryIds(connection)
            val alreadySynced = synchronized(lock) { connection.id in syncedSavedConnections }
            if (current.libraries.isNotEmpty()) {
                _summaries.update { it + (connection.id to current.summary(selectedIds)) }
                if (!alreadySynced) {
                    mutexFor(connection.id).withLock {
                        val stillNeedsSync = synchronized(lock) { connection.id !in syncedSavedConnections }
                        if (stillNeedsSync) {
                            syncIndexToSavedIfEnabled(session, current)
                        }
                    }
                }
            } else if (autoIndexMissing && connection.selectedLibraries.isNotEmpty()) {
                val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull()
                if (credentials?.autoAddToSaved == true) {
                    runCatching {
                        ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        log.w(err) { "Auto-indexing SMB connection ${connection.id} for Saved library failed" }
                        AppDiagnostics.recordError("SmbProvider", "Auto-index failed for ${connection.name}", err)
                    }
                }
            }
        }
    }

    internal suspend fun syncIndexToSavedIfEnabled(
        session: ServerSession,
        index: SmbConnectionIndex,
    ) {
        val connectionId = session.connection.id
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return
        if (!session.connection.enabled || !credentials.autoAddToSaved) {
            synchronized(lock) { syncedSavedConnections.remove(connectionId) }
            removeSavedItems(connectionId)
            return
        }
        val selectedLibs = session.connection.selectedLibraries.mapNotNull { lib ->
            index.libraries[lib.id]?.let { indexed -> lib.kind to indexed }
        }
        val movies = mutableListOf<SmbIndexedMovie>()
        val rawSeries = mutableListOf<SmbIndexedSeries>()
        val seenMovieKeys = mutableSetOf<String>()
        for ((kind, indexed) in selectedLibs) {
            if (kind != ServerMediaKind.SERIES) {
                for (movie in indexed.movies) {
                    val key = smbContentDedupKey(movie.externalIds, movie.displayTitle, movie.displayYear)
                    if (seenMovieKeys.add(key)) movies += movie
                }
            }
            if (kind != ServerMediaKind.MOVIE) {
                rawSeries.addAll(indexed.series)
            }
        }
        val series = SmbIndexer.mergeEnrichedSeries(rawSeries)
        val artPaths = buildList {
            movies.forEach { m ->
                if (m.metadata.posterUrl == null) m.localPosterPath?.let(::add)
                if (m.metadata.backdropUrl == null) m.localBackdropPath?.let(::add)
                if (m.metadata.logoUrl == null) m.localLogoPath?.let(::add)
            }
            series.forEach { s ->
                if (s.metadata.posterUrl == null) s.localPosterPath?.let(::add)
                if (s.metadata.backdropUrl == null) s.localBackdropPath?.let(::add)
                if (s.metadata.logoUrl == null) s.localLogoPath?.let(::add)
            }
        }
        val mapper = mapperFor(session, artPaths)
        val savedAt = nowMs()
        val libraryItems = buildList(movies.size + series.size) {
            movies.forEach { add(mapper.movieLibraryItem(it, savedAt)) }
            series.forEach { add(mapper.seriesLibraryItem(it, savedAt)) }
        }
        syncSavedItems(connectionId, libraryItems)
        synchronized(lock) { syncedSavedConnections += connectionId }
    }

    suspend fun reindex(
        connectionId: String,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbIndexSummary = withContext(workDispatcher) {
        requireSupported()
        val session = ServerRepository.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val index = ensureAllSelectedLibrariesIndexed(
            session = session,
            forceRefresh = true,
            forceRebuildMetadata = forceRebuildMetadata,
            retryMissingMetadata = retryMissingMetadata,
        )
        index.summary(activeSelectedLibraryIds(session.connection))
    }

    internal suspend fun ensureLibraryIndexed(
        session: ServerSession,
        library: ServerLibrary,
        forceRefresh: Boolean,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbIndexedLibrary {
        if (library.browseOnly) {
            return SmbIndexedLibrary(libraryId = library.id, name = library.name, kind = library.kind)
        }
        val connectionId = session.connection.id
        if (!forceRefresh) {
            val warmHit = synchronized(lock) {
                val lib = memoryIndexes[connectionId]?.libraries?.get(library.id)?.takeIf { it.kind == library.kind }
                if (lib != null && connectionId in syncedSavedConnections) lib else null
            }
            if (warmHit != null) return warmHit
        }
        return withContext(workDispatcher) {
            val startedGeneration = generationOf(connectionId)
            val mutex = mutexFor(connectionId)
            if (!forceRefresh) {
                val cachedIndex = loadOrCreateIndex(connectionId)
                val cachedLib = cachedIndex.libraries[library.id]
                if (cachedLib != null && cachedLib.kind == library.kind) {
                    val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                    if (needsSavedSync && generationOf(connectionId) == startedGeneration) {
                        mutex.withLock {
                            val stillNeeds = synchronized(lock) { connectionId !in syncedSavedConnections }
                            if (stillNeeds && generationOf(connectionId) == startedGeneration) {
                                syncIndexToSavedIfEnabled(session, cachedIndex)
                            }
                        }
                    }
                    return@withContext cachedLib
                }
            }
            mutex.withLock {
                val current = loadOrCreateIndex(connectionId)
                val existing = current.libraries[library.id]
                if (!forceRefresh && existing != null && existing.kind == library.kind) {
                    val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                    if (needsSavedSync && generationOf(connectionId) == startedGeneration) {
                        syncIndexToSavedIfEnabled(session, current)
                    }
                    return@withLock existing
                }
                val location = SmbLocation.parse(session.connection.address).location
                val credentials = SmbCredentials.decode(session.token)
                val selectedIds = activeSelectedLibraryIds(session.connection)
                val excludedPaths = browseOnlyPathsFor(session.connection)
                val sidecarNfoMap = if (useStreamingIndexRead) {
                    withContext(ioDispatcher) { SmbIndexStorage.readNfoCache(connectionId, json) }.toMutableMap()
                } else {
                    mutableMapOf()
                }
                val previousLibNfo = sidecarNfoMap[library.id]?.takeIf { it.isNotEmpty() }
                var lastProgressEmitMs = 0L
                var lastProgressPhase: SmbIndexPhase? = null
                _indexFailures.update { it - connectionId }
                try {
                    val rawUpdatedLibrary = indexer.indexLibrary(
                        connectionId = connectionId,
                        location = location,
                        credentials = credentials,
                        library = library,
                        previous = existing,
                        forceRefresh = forceRebuildMetadata,
                        excludedPaths = excludedPaths,
                        onProgress = { progressUpdate ->
                            if (generationOf(connectionId) == startedGeneration) {
                                val now = nowMs()
                                val phaseChanged = progressUpdate.phase != lastProgressPhase
                                val finished = progressUpdate.phase == SmbIndexPhase.ENRICHING &&
                                    progressUpdate.totalToEnrich > 0 &&
                                    progressUpdate.enrichedItems >= progressUpdate.totalToEnrich
                                if (phaseChanged || finished || now - lastProgressEmitMs >= PROGRESS_THROTTLE_MS) {
                                    lastProgressEmitMs = now
                                    lastProgressPhase = progressUpdate.phase
                                    _progress.update { it + (connectionId to progressUpdate) }
                                }
                            }
                        },
                        onScanComplete = null,
                        previousNfoCacheOverride = previousLibNfo,
                        retryNegativeCache = retryMissingMetadata,
                        forceRebuildMetadata = forceRebuildMetadata,
                    )
                    val updatedLibrary = if (useStreamingIndexWrite) {
                        if (rawUpdatedLibrary.nfoCache.isNotEmpty()) {
                            sidecarNfoMap[library.id] = rawUpdatedLibrary.nfoCache
                        } else {
                            sidecarNfoMap.remove(library.id)
                        }
                        if (rawUpdatedLibrary.nfoCache.isNotEmpty()) {
                            rawUpdatedLibrary.copy(nfoCache = emptyMap())
                        } else {
                            rawUpdatedLibrary
                        }
                    } else {
                        rawUpdatedLibrary
                    }
                    if (generationOf(connectionId) == startedGeneration) {
                        val libraryChanged = existing == null ||
                            updatedLibrary.kind != existing.kind ||
                            updatedLibrary.fileFingerprints != existing.fileFingerprints ||
                            updatedLibrary.movies != existing.movies ||
                            updatedLibrary.series != existing.series
                        if (libraryChanged) {
                            if (useStreamingIndexWrite) {
                                withContext(ioDispatcher) {
                                    SmbIndexStorage.writeNfoCache(connectionId, sidecarNfoMap, json)
                                }
                            }
                            val updatedIndex = current.copy(
                                indexedAtEpochMs = nowMs(),
                                libraries = current.libraries + (library.id to updatedLibrary),
                                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                            )
                            saveIndex(connectionId, updatedIndex, selectedIds)
                            syncIndexToSavedIfEnabled(session, updatedIndex)
                            ServerRepository.notifyIndexUpdated()
                        } else {
                            val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                            if (needsSavedSync && current.libraries.isNotEmpty()) {
                                syncIndexToSavedIfEnabled(session, current)
                            }
                        }
                    }
                    updatedLibrary
                } catch (error: Throwable) {
                    if (error !is CancellationException) {
                        val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                        _indexFailures.update { it + (connectionId to failure) }
                        AppDiagnostics.recordError("SmbProvider", "Failed indexing ${library.name}: ${error.message}", error)
                    }
                    throw error
                } finally {
                    _progress.update { it - connectionId }
                }
            }
        }
    }

    private suspend fun ensureAllSelectedLibrariesIndexed(
        session: ServerSession,
        forceRefresh: Boolean,
        forceRebuildMetadata: Boolean = false,
        retryMissingMetadata: Boolean = forceRebuildMetadata,
    ): SmbConnectionIndex {
        val connectionId = session.connection.id
        val selected = session.connection.selectedLibraries
        if (!forceRefresh) {
            val warmHit = synchronized(lock) {
                val cached = memoryIndexes[connectionId]
                if (cached != null &&
                    connectionId in syncedSavedConnections &&
                    selected.none { lib ->
                        val c = cached.libraries[lib.id]
                        c == null || c.kind != lib.kind
                    }
                ) {
                    cached
                } else {
                    null
                }
            }
            if (warmHit != null) return warmHit
        }
        return withContext(workDispatcher) {
            val startedGeneration = generationOf(connectionId)
            val selectedIds = activeSelectedLibraryIds(session.connection)
            val mutex = mutexFor(connectionId)

            // When forceRefresh is false, check fast-path without locking; when forceRefresh is true,
            // do NOT pin an extra reference to the old index outside mutex.withLock!
            if (!forceRefresh) {
                val current = loadOrCreateIndex(connectionId)
                val needsScan = selected.any { lib ->
                    val cached = current.libraries[lib.id]
                    cached == null || cached.kind != lib.kind
                }
                if (!needsScan) {
                    val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                    if (needsSavedSync && current.libraries.isNotEmpty() && generationOf(connectionId) == startedGeneration) {
                        mutex.withLock {
                            val stillNeeds = synchronized(lock) { connectionId !in syncedSavedConnections }
                            if (stillNeeds && generationOf(connectionId) == startedGeneration) {
                                syncIndexToSavedIfEnabled(session, current)
                            }
                        }
                    }
                    return@withContext current
                }
                if (mutex.isLocked && current.libraries.isNotEmpty()) {
                    return@withContext current
                }
            }

            mutex.withLock {
                var index = loadOrCreateIndex(connectionId)
                val location = SmbLocation.parse(session.connection.address).location
                val credentials = SmbCredentials.decode(session.token)
                val excludedPaths = browseOnlyPathsFor(session.connection)
                val sidecarNfoMap = if (useStreamingIndexRead) {
                    withContext(ioDispatcher) { SmbIndexStorage.readNfoCache(connectionId, json) }.toMutableMap()
                } else {
                    mutableMapOf()
                }
                var nfoSidecarDirty = false
                var lastProgressEmitMs = 0L
                var lastProgressPhase: SmbIndexPhase? = null
                _indexFailures.update { it - connectionId }
                try {
                    val selectedKeySet = selected.mapTo(mutableSetOf()) { it.id }
                    val hadStaleLibraries = index.libraries.keys.any { it !in selectedKeySet }
                    if (hadStaleLibraries && useStreamingIndexWrite) {
                        if (sidecarNfoMap.keys.retainAll(selectedKeySet)) {
                            nfoSidecarDirty = true
                        }
                    }
                    val updatedLibs = index.libraries
                        .filterKeys { it in selectedKeySet }
                        .toMutableMap()
                    var needsFinalPersist = false
                    var hadProgressivePersist = false
                    var lastPersistAtMs = nowMs()
                    selected.forEachIndexed { libIdx, library ->
                        if (generationOf(connectionId) != startedGeneration) return@forEachIndexed
                        val existing = updatedLibs[library.id]
                        if (!forceRefresh && existing != null && existing.kind == library.kind) return@forEachIndexed
                        val previousLibNfo = sidecarNfoMap[library.id]?.takeIf { it.isNotEmpty() }
                        val rawScanned = indexer.indexLibrary(
                            connectionId = connectionId,
                            location = location,
                            credentials = credentials,
                            library = library,
                            previous = existing,
                            forceRefresh = forceRebuildMetadata,
                            excludedPaths = excludedPaths,
                            onProgress = { progressUpdate ->
                                if (generationOf(connectionId) == startedGeneration) {
                                    val now = nowMs()
                                    val phaseChanged = progressUpdate.phase != lastProgressPhase
                                    val finished = progressUpdate.phase == SmbIndexPhase.ENRICHING &&
                                        progressUpdate.totalToEnrich > 0 &&
                                        progressUpdate.enrichedItems >= progressUpdate.totalToEnrich
                                    if (phaseChanged || finished || now - lastProgressEmitMs >= PROGRESS_THROTTLE_MS) {
                                        lastProgressEmitMs = now
                                        lastProgressPhase = progressUpdate.phase
                                        _progress.update { it + (connectionId to progressUpdate) }
                                    }
                                }
                            },
                            onScanComplete = null,
                            previousNfoCacheOverride = previousLibNfo,
                            retryNegativeCache = retryMissingMetadata,
                            forceRebuildMetadata = forceRebuildMetadata,
                        )
                        val scanned = if (useStreamingIndexWrite) {
                            val nextNfo = rawScanned.nfoCache
                            if (nextNfo != sidecarNfoMap[library.id].orEmpty()) {
                                if (nextNfo.isNotEmpty()) sidecarNfoMap[library.id] = nextNfo
                                else sidecarNfoMap.remove(library.id)
                                nfoSidecarDirty = true
                            }
                            if (nextNfo.isNotEmpty()) rawScanned.copy(nfoCache = emptyMap()) else rawScanned
                        } else {
                            rawScanned
                        }
                        val libraryChanged = existing == null ||
                            scanned.kind != existing.kind ||
                            scanned.fileFingerprints != existing.fileFingerprints ||
                            scanned.movies != existing.movies ||
                            scanned.series != existing.series
                        if (libraryChanged) {
                            needsFinalPersist = true
                            updatedLibs[library.id] = scanned
                            index = index.copy(
                                indexedAtEpochMs = nowMs(),
                                libraries = updatedLibs.toMap(),
                                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                            )
                            if (generationOf(connectionId) == startedGeneration && selected.size > 1) {
                                val isNotLast = libIdx < selected.lastIndex
                                val itemCount = scanned.movies.size + scanned.series.size
                                val elapsedSincePersist = (nowMs() - lastPersistAtMs).coerceAtLeast(0L)
                                if (isNotLast &&
                                    (elapsedSincePersist >= PROGRESSIVE_PERSIST_INTERVAL_MS || itemCount >= PROGRESSIVE_PERSIST_ITEM_THRESHOLD)
                                ) {
                                    if (useStreamingIndexWrite && nfoSidecarDirty) {
                                        withContext(ioDispatcher) {
                                            SmbIndexStorage.writeNfoCache(connectionId, sidecarNfoMap, json)
                                        }
                                        nfoSidecarDirty = false
                                    }
                                    saveIndex(connectionId, index, selectedIds, notifyTailnet = false)
                                    syncIndexToSavedIfEnabled(session, index)
                                    ServerRepository.notifyIndexUpdated()
                                    lastPersistAtMs = nowMs()
                                    needsFinalPersist = false
                                    hadProgressivePersist = true
                                } else {
                                    // Keep memory/UI summary fresh between small/fast libraries without duplicating disk writes.
                                    synchronized(lock) { memoryIndexes[connectionId] = index }
                                    _summaries.update { it + (connectionId to index.summary(selectedIds)) }
                                }
                            }
                        }
                    }
                    if (generationOf(connectionId) == startedGeneration) {
                        if (needsFinalPersist || hadStaleLibraries) {
                            if (useStreamingIndexWrite && nfoSidecarDirty) {
                                withContext(ioDispatcher) {
                                    SmbIndexStorage.writeNfoCache(connectionId, sidecarNfoMap, json)
                                }
                            }
                            index = index.copy(
                                indexedAtEpochMs = nowMs(),
                                libraries = updatedLibs.toMap(),
                                negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
                            )
                            saveIndex(connectionId, index, selectedIds, notifyTailnet = true)
                            syncIndexToSavedIfEnabled(session, index)
                            ServerRepository.notifyIndexUpdated()
                        } else {
                            if (hadProgressivePersist) {
                                TailnetPlatformService.onLocalSmbChanged()
                            }
                            val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                            if (needsSavedSync && index.libraries.isNotEmpty()) {
                                syncIndexToSavedIfEnabled(session, index)
                            }
                        }
                    }
                    index
                } catch (error: Throwable) {
                    if (error !is CancellationException) {
                        val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                        _indexFailures.update { it + (connectionId to failure) }
                        AppDiagnostics.recordError("SmbProvider", "SMB indexing failed for ${session.connection.name}: ${error.message}", error)
                    }
                    throw error
                } finally {
                    _progress.update { it - connectionId }
                }
            }
        }
    }

    private suspend fun enrichSeriesEpisodesIfNeeded(
        session: ServerSession,
        library: SmbIndexedLibrary,
        series: SmbIndexedSeries,
    ): SmbIndexedSeries {
        val tmdbId = series.externalIds.tmdb ?: return series
        if (!enricher.isConfigured()) return series
        val seasonsNeeded = series.episodes.map { it.season }.distinct().filterNot { it in series.enrichedSeasons }
        if (seasonsNeeded.isEmpty()) return series

        val connectionId = session.connection.id
        val startedGeneration = generationOf(connectionId)
        val seasonData = mutableMapOf<Int, Map<Int, SmbEpisodeMetadata>>()
        for (seasonNum in seasonsNeeded) {
            val fetched = runCatching { enricher.fetchSeasonEpisodes(tmdbId, seasonNum) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                .orEmpty()
            if (fetched.isNotEmpty()) {
                seasonData[seasonNum] = fetched
            }
        }
        if (seasonData.isEmpty()) return series

        val updatedEpisodes = series.episodes.map { ep ->
            val meta = seasonData[ep.season]?.get(ep.episode) ?: return@map ep
            ep.copy(
                title = meta.title ?: ep.title,
                overview = meta.overview ?: ep.overview,
                airDate = meta.airDate ?: ep.airDate,
                thumbnailUrl = meta.thumbnailUrl ?: ep.thumbnailUrl,
                runtimeMinutes = meta.runtimeMinutes ?: ep.runtimeMinutes,
                rating = meta.rating ?: ep.rating,
            )
        }
        val updatedSeries = series.copy(
            episodes = updatedEpisodes,
            enrichedSeasons = series.enrichedSeasons + seasonData.keys,
        )

        mutexFor(connectionId).withLock {
            if (generationOf(connectionId) != startedGeneration) return@withLock
            val current = loadOrCreateIndex(connectionId)
            val lib = current.libraries[library.libraryId] ?: return@withLock
            val nextLib = lib.copy(
                series = lib.series.map { if (it.id == series.id) updatedSeries else it },
            )
            saveIndex(connectionId, current.copy(libraries = current.libraries + (library.libraryId to nextLib)))
        }
        return updatedSeries
    }

    private suspend fun autoDiscoverFolders(
        location: SmbLocation,
        credentials: SmbCredentials,
    ): List<SmbFolderConfig> {
        val entries = transport.listDirectory(location, credentials, relativePath = "")
        val dirs = entries
            .filter { it.isDirectory && !SmbFilenameParser.isIgnoredDirectory(it.name) }
            .sortedBy { it.name.lowercase() }
        val directVideos = entries.filter {
            !it.isDirectory && SmbFilenameParser.isVideoFile(it.name) && !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes)
        }

        val hasSeasonDir = dirs.any { SmbFilenameParser.parseSeasonFolderNumber(it.name) != null }
        val hasSeasonHintDir = dirs.any {
            val (stripped, seasonHint) = SmbFilenameParser.extractShowTitleAndSeasonHint(it.name)
            seasonHint != null && stripped.isNotBlank()
        }
        val hasLibraryNamedDir = dirs.any { dir ->
            val trimmedName = dir.name.trim()
            val (stripped, seasonHint) = SmbFilenameParser.extractShowTitleAndSeasonHint(trimmedName)
            val hasSeasonHint = SmbFilenameParser.parseSeasonFolderNumber(trimmedName) != null ||
                seasonHint != null ||
                (stripped.isNotBlank() && stripped.length < trimmedName.length)
            val looksLikeMediaFolder = SmbFilenameParser.parseTitleAndYear(trimmedName).second != null ||
                SmbFilenameParser.extractExternalIds(trimmedName).hasAny
            !hasSeasonHint &&
                !looksLikeMediaFolder &&
                SmbFilenameParser.inferLibraryKindFromFolderName(trimmedName) != ServerMediaKind.MIXED
        }
        val rootKind = SmbFilenameParser.inferLibraryKindFromFolderName(location.defaultLibraryName)
        val movieYearFolderCount = dirs.count { dir ->
            SmbFilenameParser.parseTitleAndYear(dir.name).second != null
        }
        val looksLikeTitleListing = !hasLibraryNamedDir && (
            rootKind != ServerMediaKind.MIXED ||
                hasSeasonHintDir ||
                (dirs.isNotEmpty() && movieYearFolderCount * 2 >= dirs.size) ||
                dirs.size > 12
            )

        // If the share root directly holds video files, season folders, or individual movie/show folders (e.g. smb://nas/Movies),
        // expose the root itself as a single library.
        if (dirs.isEmpty() || directVideos.isNotEmpty() || hasSeasonDir || looksLikeTitleListing) {
            val resolvedRootKind = if (hasSeasonHintDir && rootKind == ServerMediaKind.MIXED) {
                ServerMediaKind.SERIES
            } else {
                rootKind
            }
            return listOf(
                SmbFolderConfig(
                    path = "",
                    name = location.defaultLibraryName,
                    kind = resolvedRootKind,
                    selected = true,
                ),
            )
        }

        return dirs.map { dir ->
            SmbFolderConfig(
                path = dir.relativePath,
                name = dir.name,
                kind = SmbFilenameParser.inferLibraryKindFromFolderName(dir.name),
                selected = true,
            )
        }
    }

    private suspend fun mapperFor(
        session: ServerSession,
        localArtPaths: List<String> = emptyList(),
    ): SmbMapper {
        val connectionId = session.connection.id
        val authFingerprint = "${session.connection.address}|${session.token}"
        val credentialsChanged = synchronized(lock) {
            val previous = connectionAuthFingerprints[connectionId]
            if (previous != null && previous != authFingerprint) {
                localArtUrls.keys.removeAll { it.startsWith("$connectionId|") }
                connectionAuthFingerprints[connectionId] = authFingerprint
                true
            } else {
                connectionAuthFingerprints[connectionId] = authFingerprint
                false
            }
        }
        if (credentialsChanged) {
            transport.releaseConnectionStreams(connectionId)
        }

        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull()
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull()

        // Prefer deterministic, stateless on-demand SMB artwork URLs: zero token-map RAM and never
        // self-evicts posters even for 10,000+ item libraries.
        if (location != null && credentials != null) {
            val probePath = localArtPaths.firstOrNull() ?: "poster.jpg"
            val supportsStateless = runCatching {
                transport.buildArtworkUrl(connectionId, location, credentials, probePath) != null
            }.getOrDefault(false)
            if (supportsStateless) {
                return SmbMapper(connectionId = connectionId) { localPath ->
                    if (localPath.isNullOrBlank()) return@SmbMapper null
                    runCatching {
                        transport.buildArtworkUrl(connectionId, location, credentials, localPath)
                    }.getOrNull()
                }
            }
        }

        // Legacy/mock fallback for test transports that only implement openStreamUrl().
        val batchResolvedUrls = if (localArtPaths.isNotEmpty() && location != null && credentials != null) {
            val distinctPaths = localArtPaths.distinct()
            val resolved = HashMap<String, String>(distinctPaths.size)
            for (artPath in distinctPaths) {
                val cacheKey = "$connectionId|$artPath"
                val existing = synchronized(lock) { localArtUrls[cacheKey]?.second }
                if (existing != null) {
                    resolved[artPath] = existing
                } else {
                    runCatching {
                        transport.openStreamUrl(
                            connectionId = connectionId,
                            location = location,
                            credentials = credentials,
                            relativePath = artPath,
                            fileName = artPath.substringAfterLast('/'),
                            sizeBytes = null,
                        )
                    }.getOrNull()?.let { handle ->
                        resolved[artPath] = handle.url
                        synchronized(lock) {
                            localArtUrls[cacheKey] = handle.token to handle.url
                        }
                    }
                }
            }
            resolved
        } else {
            emptyMap()
        }
        return SmbMapper(connectionId = connectionId) { localPath ->
            if (localPath.isNullOrBlank()) return@SmbMapper null
            batchResolvedUrls[localPath] ?: synchronized(lock) { localArtUrls["$connectionId|$localPath"]?.second }
        }
    }

    private sealed interface PageItem {
        val id: String
        val sortName: String

        data class Movie(val movie: SmbIndexedMovie) : PageItem {
            override val id: String get() = movie.id
            override val sortName: String get() = movie.displayTitle.lowercase()
        }

        data class Series(val series: SmbIndexedSeries) : PageItem {
            override val id: String get() = series.id
            override val sortName: String get() = series.displayTitle.lowercase()
        }
    }

    private fun orderedPageItems(
        indexed: SmbIndexedLibrary,
        kind: ServerMediaKind,
    ): List<PageItem> = when (kind) {
        ServerMediaKind.MOVIE -> indexed.movies.map(PageItem::Movie)
        ServerMediaKind.SERIES -> indexed.series.map(PageItem::Series)
        else -> (indexed.movies.map(PageItem::Movie) + indexed.series.map(PageItem::Series))
            .sortedBy { it.sortName }
    }

    private fun findMediaFile(
        index: SmbConnectionIndex,
        itemId: String,
        mediaSourceId: String?,
    ): SmbMediaFile? {
        for (lib in index.libraries.values) {
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                return movie.files.firstOrNull { it.relativePath == mediaSourceId } ?: movie.files.firstOrNull()
            }
            for (series in lib.series) {
                series.episodes.firstOrNull { it.id == itemId }?.let { ep ->
                    return ep.files.firstOrNull { it.relativePath == mediaSourceId } ?: ep.files.firstOrNull()
                }
            }
        }
        return null
    }

    private fun scoreSearchMatch(
        normQuery: String,
        queryTokens: List<String>,
        title: String,
        originalTitle: String?,
        parsedTitle: String,
        year: Int?,
    ): Int {
        val candidates = listOfNotNull(title, originalTitle, parsedTitle)
            .map(SmbFilenameParser::normalizeTitleKey)
            .filter { it.isNotEmpty() }
            .distinct()
        var best = 0
        for (candidate in candidates) {
            val score = when {
                candidate == normQuery -> 100
                candidate.startsWith(normQuery) -> 80
                candidate.contains(normQuery) -> 60
                queryTokens.all { token -> candidate.contains(token) || (year != null && token == year.toString()) } -> 40
                else -> 0
            }
            if (score > best) best = score
        }
        return best
    }

    internal fun cachedIndexOrLoad(connectionId: String): SmbConnectionIndex? {
        synchronized(lock) { memoryIndexes[connectionId] }?.let { return it }
        return loadIndexFromCache(connectionId)
    }

    internal suspend fun readBinaryFileForTailnet(
        connectionId: String,
        relativePath: String,
        maxBytes: Int = 8 * 1024 * 1024,
    ): ByteArray? {
        if (!transport.isSupported) return null
        val session = ServerRepository.session(connectionId) ?: return null
        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull() ?: return null
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return null
        return transport.readBinaryFile(location, credentials, normalizeSmbRelativePath(relativePath), maxBytes)
    }

    internal fun resolveMediaFileForTailnet(
        connectionId: String,
        itemId: String,
        mediaSourceId: String?,
    ): Triple<SmbLocation, SmbCredentials, SmbMediaFile>? {
        val session = ServerRepository.session(connectionId) ?: return null
        val location = runCatching { SmbLocation.parse(session.connection.address).location }.getOrNull() ?: return null
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return null
        val index = cachedIndexOrLoad(connectionId) ?: return null
        val file = findMediaFile(index, itemId, mediaSourceId) ?: return null
        return Triple(location, credentials, file)
    }

    internal fun activeTransport(): SmbTransport = transport

    private fun loadOrCreateIndex(connectionId: String): SmbConnectionIndex {
        synchronized(lock) { memoryIndexes[connectionId] }?.let { return it }
        return loadIndexFromCache(connectionId) ?: SmbConnectionIndex()
    }

    private fun loadIndexFromCache(connectionId: String): SmbConnectionIndex? {
        val perConnLock = synchronized(lock) {
            connectionLoadLocks.getOrPut(connectionId) { SynchronizedObject() }
        }
        return synchronized(perConnLock) {
            synchronized(lock) { memoryIndexes[connectionId] }?.let { return@synchronized it }
            val (decoded, migrated) = decodeAndMigrateIndex(connectionId) ?: return@synchronized null
            synchronized(lock) { memoryIndexes[connectionId] = decoded }
            val selectedIds = activeSelectedLibraryIds(ServerRepository.connection(connectionId))
            val summary = decoded.summary(selectedIds)
            _summaries.update { it + (connectionId to summary) }
            if (migrated) {
                runCatching {
                    if (useStreamingIndexWrite) {
                        SmbIndexStorage.writeIndex(connectionId, decoded, json)
                    } else {
                        indexStorageWrite(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), decoded))
                    }
                }.onFailure { err ->
                    log.w { "Failed to persist migrated SMB index for $connectionId: ${err.message}" }
                }
            }
            if (useStreamingIndexWrite) {
                runCatching {
                    SmbIndexStorage.writeSummary(
                        connectionId,
                        SmbIndexSummarySidecar(
                            version = SMB_INDEX_VERSION,
                            indexedAtEpochMs = decoded.indexedAtEpochMs,
                            movieCount = summary.movieCount,
                            seriesCount = summary.seriesCount,
                            episodeCount = summary.episodeCount,
                            fileCount = summary.fileCount,
                            libraryIds = decoded.libraries.keys.toList(),
                            libraryItemCounts = decoded.libraries.mapValues { (_, lib) -> lib.movies.size + lib.series.size },
                        ),
                        json,
                    )
                }
            }
            decoded
        }
    }

    /**
     * Decodes and (if needed) migrates the persisted SMB index in its own stack frame so the
     * pre-migration [SmbConnectionIndex] is never retained on the caller's stack during subsequent
     * disk serialization in [loadIndexFromCache].
     */
    private fun decodeAndMigrateIndex(connectionId: String): Pair<SmbConnectionIndex, Boolean>? {
        val rawDecoded = try {
            if (useStreamingIndexRead) {
                SmbIndexStorage.readIndex(connectionId, json)
            } else {
                val raw = indexStorageRead(connectionId) ?: return null
                json.decodeFromString(SmbConnectionIndex.serializer(), raw)
            }
        } catch (err: Throwable) {
            log.w { "Failed to decode SMB index cache for $connectionId: ${err.message}" }
            AppDiagnostics.recordError("SmbProvider", "Failed to load SMB index cache for $connectionId", err)
            null
        }?.takeIf { it.version in 1..SMB_INDEX_VERSION } ?: return null
        val needsVersionMigration = rawDecoded.version < SMB_INDEX_VERSION
        val needsNfoSpill = useStreamingIndexWrite && rawDecoded.libraries.values.any { it.nfoCache.isNotEmpty() }
        val needsNegCacheReset = rawDecoded.negativeCacheEpoch < SMB_NEGATIVE_CACHE_EPOCH &&
            rawDecoded.libraries.values.any { lib ->
                lib.movies.any { !it.metadata.tmdbEnriched && it.metadata.tmdbLastAttemptEpochMs != null } ||
                    lib.series.any { !it.metadata.tmdbEnriched && it.metadata.tmdbLastAttemptEpochMs != null }
            }
        val migrated = needsVersionMigration || needsNfoSpill || needsNegCacheReset
        if (!migrated) return rawDecoded to false

        if (needsNfoSpill) {
            val spilled = linkedMapOf<String, Map<String, ParsedNfoMetadata>>()
            rawDecoded.libraries.forEach { (libId, lib) ->
                if (lib.nfoCache.isNotEmpty()) spilled[libId] = lib.nfoCache
            }
            if (spilled.isNotEmpty()) {
                runCatching { SmbIndexStorage.writeNfoCache(connectionId, spilled, json) }
            }
        }
        val baseIndexedAt = rawDecoded.indexedAtEpochMs
        val pendingLibs = LinkedHashMap(rawDecoded.libraries)
        val migratedLibs = linkedMapOf<String, SmbIndexedLibrary>()
        val iterator = pendingLibs.entries.iterator()
        while (iterator.hasNext()) {
            val (libId, lib) = iterator.next()
            iterator.remove()
            var movies = if (needsVersionMigration) {
                SmbIndexer.mergeEnrichedMovies(lib.movies).sortedBy { it.displayTitle.lowercase() }
            } else {
                lib.movies
            }
            var series = if (needsVersionMigration) {
                SmbIndexer.mergeEnrichedSeries(lib.series).sortedBy { it.displayTitle.lowercase() }
            } else {
                lib.series
            }
            if (needsNegCacheReset) {
                movies = movies.map { m ->
                    if (!m.metadata.tmdbEnriched && m.metadata.tmdbLastAttemptEpochMs != null) {
                        m.copy(metadata = m.metadata.copy(tmdbLastAttemptEpochMs = null))
                    } else {
                        m
                    }
                }
                series = series.map { s ->
                    if (!s.metadata.tmdbEnriched && s.metadata.tmdbLastAttemptEpochMs != null) {
                        s.copy(metadata = s.metadata.copy(tmdbLastAttemptEpochMs = null))
                    } else {
                        s
                    }
                }
            }
            migratedLibs[libId] = lib.copy(
                movies = movies,
                series = series,
                nfoCache = if (useStreamingIndexWrite) emptyMap() else lib.nfoCache,
            )
        }
        return SmbConnectionIndex(
            version = SMB_INDEX_VERSION,
            indexedAtEpochMs = baseIndexedAt,
            libraries = migratedLibs,
            negativeCacheEpoch = SMB_NEGATIVE_CACHE_EPOCH,
        ) to true
    }

    private suspend fun saveIndex(
        connectionId: String,
        index: SmbConnectionIndex,
        selectedLibraryIds: Set<String>? = null,
        notifyTailnet: Boolean = true,
    ) {
        synchronized(lock) { memoryIndexes[connectionId] = index }
        val summary = index.summary(selectedLibraryIds)
        _summaries.update { it + (connectionId to summary) }
        withContext(ioDispatcher) {
            try {
                if (useStreamingIndexWrite) {
                    SmbIndexStorage.writeIndex(connectionId, index, json)
                    SmbIndexStorage.writeSummary(
                        connectionId,
                        SmbIndexSummarySidecar(
                            version = SMB_INDEX_VERSION,
                            indexedAtEpochMs = index.indexedAtEpochMs,
                            movieCount = summary.movieCount,
                            seriesCount = summary.seriesCount,
                            episodeCount = summary.episodeCount,
                            fileCount = summary.fileCount,
                            libraryIds = index.libraries.keys.toList(),
                            libraryItemCounts = index.libraries.mapValues { (_, lib) -> lib.movies.size + lib.series.size },
                        ),
                        json,
                    )
                } else {
                    indexStorageWrite(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), index))
                }
            } catch (err: Throwable) {
                log.w { "Failed to persist SMB index for $connectionId: ${err.message}" }
                AppDiagnostics.recordError("SmbProvider", "Failed to persist SMB index for $connectionId", err)
            }
        }
        if (notifyTailnet) {
            TailnetPlatformService.onLocalSmbChanged()
        }
    }

    private fun activeSelectedLibraryIds(connection: ServerConnection?): Set<String>? =
        connection?.takeIf { it.libraries.isNotEmpty() }?.selectedLibraries?.mapTo(mutableSetOf()) { it.id }

    private fun browseOnlyPathsFor(connection: ServerConnection): Set<String> =
        connection.browseOnlyLibraries.mapTo(mutableSetOf()) { normalizeSmbRelativePath(it.id) }

    private fun generationOf(connectionId: String): Long = synchronized(lock) {
        connectionGenerations[connectionId] ?: 0L
    }

    private fun mutexFor(connectionId: String): Mutex = synchronized(lock) {
        connectionMutexes.getOrPut(connectionId) { Mutex() }
    }

    private fun requireSupported() {
        if (!transport.isSupported) {
            throw ServerException(ServerFailure.UNSUPPORTED, "SMB is not supported on this platform")
        }
    }

    companion object {
        const val ID = "smb"
        private const val PROGRESS_THROTTLE_MS = 400L
        private const val PROGRESSIVE_PERSIST_INTERVAL_MS = 4_000L
        private const val PROGRESSIVE_PERSIST_ITEM_THRESHOLD = 20
        private const val CLEAN_DIR_WORKERS = 2
        private val DEFAULT_INDEX_READ: (String) -> String? = { SmbIndexStorage.read(it) }
        private val DEFAULT_INDEX_WRITE: (String, String?) -> Unit = { id, raw -> SmbIndexStorage.write(id, raw) }
        val shared: SmbProvider by lazy { SmbProvider() }
    }
}
