package com.nuvio.app.features.servers.tailscale

import co.touchlab.kermit.Logger
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.JvmSmbTransport
import com.nuvio.app.features.servers.smb.SmbConnectionIndex
import com.nuvio.app.features.servers.smb.SmbFilenameParser
import com.nuvio.app.features.servers.smb.SmbHttpStreamServer
import com.nuvio.app.features.servers.smb.SmbIndexedEpisode
import com.nuvio.app.features.servers.smb.SmbIndexedMovie
import com.nuvio.app.features.servers.smb.SmbIndexedSeries
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.smb.SmbRandomAccessSource
import com.nuvio.app.features.servers.smb.smbSeriesCanMerge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class NuvioTailnetHostServer(
    private val localHostnameProvider: () -> String = { TailscaleRepository.uiState.value.hostname ?: TailscalePlatformBridge.defaultHostname() },
    private val localNodeIdProvider: () -> String = { TailscaleRepository.uiState.value.selfIp ?: localHostnameProvider() },
    private val enabledSmbConnectionsProvider: () -> List<ServerConnection> = {
        ServerRepository.enabledConnections().filter { it.providerId == SmbProvider.ID }
    },
    private val smbIndexProvider: (String) -> SmbConnectionIndex? = { connId ->
        SmbProvider.shared.cachedIndexOrLoad(connId)
    },
    private val smbEnsureLibraryIndexed: suspend (ServerConnection, String) -> SmbConnectionIndex? = { conn, libId ->
        val session = ServerRepository.session(conn.id)
        val lib = conn.libraries.firstOrNull { it.id == libId }
        if (session != null && lib != null) {
            runCatching { SmbProvider.shared.ensureLibraryIndexed(session, lib, forceRefresh = false) }
            SmbProvider.shared.cachedIndexOrLoad(conn.id)
        } else {
            SmbProvider.shared.cachedIndexOrLoad(conn.id)
        }
    },
    private val artBytesProvider: suspend (String, String) -> ByteArray? = { connId, path ->
        SmbProvider.shared.readBinaryFileForTailnet(connId, path)
    },
    private val streamSourceProvider: (String, String, String?) -> Pair<String, SmbRandomAccessSource>? = { connId, itemId, mediaSourceId ->
        val resolved = SmbProvider.shared.resolveMediaFileForTailnet(connId, itemId, mediaSourceId)
        val transport = SmbProvider.shared.activeTransport() as? JvmSmbTransport
        if (resolved != null && transport != null) {
            val (location, credentials, file) = resolved
            val src = transport.openRandomAccessSource(location, credentials, file.relativePath, file.sizeBytes)
            file.fileName to src
        } else {
            null
        }
    },
    private val smbManifestMetaProvider: ((String) -> Pair<Long, Map<String, Int>>?)? = null,
) {
    private val log = Logger.withTag("NuvioTailnetHostServer")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Synchronized
    fun ensureStarted(): Int {
        if (closed.get()) {
            closed.set(false)
            started.set(false)
        }
        val current = serverSocket
        if (started.get() && current != null && !current.isClosed) {
            return current.localPort
        }

        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(MAX_WORKER_THREADS) { runnable ->
            Thread(runnable, "nuvio-tailnet-host-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val acceptor = Thread(
            {
                while (!socket.isClosed && !closed.get()) {
                    try {
                        val client = socket.accept()
                        pool.execute { handleClient(client) }
                    } catch (_: SocketException) {
                        break
                    } catch (error: Throwable) {
                        if (!socket.isClosed && !closed.get()) {
                            log.w(error) { "Tailnet host accept error" }
                        }
                    }
                }
            },
            "nuvio-tailnet-host-accept",
        ).apply {
            isDaemon = true
            start()
        }

        serverSocket = socket
        executor = pool
        acceptThread = acceptor
        started.set(true)
        log.i { "Nuvio Tailnet library host listening on 127.0.0.1:${socket.localPort}" }
        return socket.localPort
    }

    fun localPort(): Int? = serverSocket?.takeIf { !it.isClosed }?.localPort

    @Synchronized
    fun shutdown() {
        closed.set(true)
        started.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 30_000
            conn.tcpNoDelay = true
            val input = BufferedInputStream(conn.getInputStream(), 8192)
            val output = BufferedOutputStream(conn.getOutputStream(), OUTPUT_BUFFER_SIZE)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeTextResponse(output, 400, "Bad Request", "text/plain", "Bad Request")
                return
            }

            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]
            val qIdx = target.indexOf('?')
            val path = if (qIdx >= 0) target.substring(0, qIdx) else target
            val query = if (qIdx >= 0) parseQueryParams(target.substring(qIdx + 1)) else emptyMap()

            val headers = mutableMapOf<String, String>()
            var headerCount = 0
            while (headerCount < MAX_HEADER_COUNT) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeTextResponse(output, 405, "Method Not Allowed", "text/plain", "Method Not Allowed")
                return
            }

            when (path) {
                "/v1/tailnet/manifest" -> handleManifest(output, headOnly = method == "HEAD")
                "/v1/tailnet/library" -> handleLibraryPage(output, query, headOnly = method == "HEAD")
                "/v1/tailnet/details" -> handleDetails(output, query, headOnly = method == "HEAD")
                "/v1/tailnet/search" -> handleSearch(output, query, headOnly = method == "HEAD")
                "/v1/tailnet/art" -> handleBinaryAsset(output, query, isSubtitle = false, headOnly = method == "HEAD")
                "/v1/tailnet/subtitle" -> handleBinaryAsset(output, query, isSubtitle = true, headOnly = method == "HEAD")
                "/v1/tailnet/stream" -> handleStream(output, query, headers["range"], headOnly = method == "HEAD")
                else -> writeTextResponse(output, 404, "Not Found", "text/plain", "Not Found")
            }
        }
    }

    private fun handleManifest(output: BufferedOutputStream, headOnly: Boolean) {
        val connections = enabledSmbConnectionsProvider()
        var version = 0L
        val hosted = connections.mapNotNull { conn ->
            val manifestMeta = smbManifestMetaProvider?.invoke(conn.id)
            val libs = if (manifestMeta != null) {
                val (indexedAt, countsByLib) = manifestMeta
                if (indexedAt > version) version = indexedAt
                conn.selectedLibraries.map { lib ->
                    TailnetHostedLibraryDto(
                        id = lib.id,
                        name = lib.name,
                        kind = lib.kind,
                        selected = lib.selected,
                        itemCount = countsByLib[lib.id] ?: 0,
                    )
                }
            } else {
                val index = smbIndexProvider(conn.id)
                if (index != null && index.indexedAtEpochMs > version) {
                    version = index.indexedAtEpochMs
                }
                conn.selectedLibraries.map { lib ->
                    val indexedLib = index?.libraries?.get(lib.id)
                    val count = if (indexedLib != null) indexedLib.movies.size + indexedLib.series.size else 0
                    TailnetHostedLibraryDto(
                        id = lib.id,
                        name = lib.name,
                        kind = lib.kind,
                        selected = lib.selected,
                        itemCount = count,
                    )
                }
            }
            if (libs.isEmpty()) return@mapNotNull null
            TailnetHostedConnectionDto(
                connectionId = conn.id,
                name = conn.name,
                libraries = libs,
            )
        }
        val manifest = TailnetManifestDto(
            nodeId = localNodeIdProvider(),
            hostname = localHostnameProvider(),
            catalogVersion = version,
            connections = hosted,
        )
        writeJsonResponse(output, 200, "OK", json.encodeToString(manifest), headOnly)
    }

    private fun handleLibraryPage(
        output: BufferedOutputStream,
        query: Map<String, String>,
        headOnly: Boolean,
    ) {
        val connId = query["connectionId"].orEmpty()
        val libraryId = query["libraryId"].orEmpty()
        val start = query["start"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 500

        val conn = enabledSmbConnectionsProvider().firstOrNull { it.id == connId }
        if (conn == null) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Connection not found")
            return
        }
        val library = conn.libraries.firstOrNull { it.id == libraryId }
        if (library == null || library.browseOnly || !library.selected) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Library not found")
            return
        }

        var index = smbIndexProvider(connId)
        if (index?.libraries?.get(libraryId) == null) {
            index = runBlocking { smbEnsureLibraryIndexed(conn, libraryId) }
        }
        val indexedLib = index?.libraries?.get(libraryId)
        if (indexedLib == null) {
            val emptyPage = TailnetLibraryPageDto(
                catalogVersion = index?.indexedAtEpochMs ?: 0L,
                totalCount = 0,
                items = emptyList(),
            )
            writeJsonResponse(output, 200, "OK", json.encodeToString(emptyPage), headOnly)
            return
        }

        val allTitles = buildList {
            if (library.kind != ServerMediaKind.SERIES) {
                indexedLib.movies.forEach { add(it.toTailnetDto(connId, libraryId)) }
            }
            if (library.kind != ServerMediaKind.MOVIE) {
                indexedLib.series.forEach { add(it.toTailnetDto(connId, libraryId)) }
            }
        }
        val slice = if (start >= allTitles.size) emptyList() else allTitles.subList(start, minOf(start + limit, allTitles.size))
        val page = TailnetLibraryPageDto(
            catalogVersion = index.indexedAtEpochMs,
            totalCount = allTitles.size,
            items = slice,
        )
        writeJsonResponse(output, 200, "OK", json.encodeToString(page), headOnly)
    }

    private fun handleDetails(
        output: BufferedOutputStream,
        query: Map<String, String>,
        headOnly: Boolean,
    ) {
        val connId = query["connectionId"].orEmpty()
        val itemId = query["itemId"].orEmpty()
        var index = smbIndexProvider(connId)
        if (index == null) {
            val conn = enabledSmbConnectionsProvider().firstOrNull { it.id == connId }
            if (conn != null) {
                val libs = conn.selectedLibraries
                for (lib in libs) {
                    index = runBlocking { smbEnsureLibraryIndexed(conn, lib.id) }
                    if (index != null) break
                }
            }
        }
        if (index == null) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Index not found")
            return
        }

        for ((libId, lib) in index.libraries) {
            lib.movies.firstOrNull { it.id == itemId }?.let { movie ->
                val details = TailnetItemDetailsDto(
                    item = movie.toTailnetDto(connId, libId),
                    files = movie.files.map { file ->
                        TailnetHostedEpisodeDto(
                            id = movie.id,
                            season = 0,
                            episode = 0,
                            name = movie.displayTitle,
                            mediaSourceId = file.relativePath,
                            fileName = file.fileName,
                            sizeBytes = file.sizeBytes,
                            subtitles = file.subtitles.map { sub ->
                                TailnetSubtitleDto(
                                    path = sub.relativePath,
                                    language = sub.language,
                                    title = sub.label,
                                )
                            },
                        )
                    },
                    castNames = movie.metadata.cast.map { it.name },
                    directorNames = movie.metadata.directors,
                    parsedTitle = movie.parsedTitle,
                    parsedYear = movie.parsedYear,
                    tmdbEnriched = movie.metadata.tmdbEnriched,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                )
                writeJsonResponse(output, 200, "OK", json.encodeToString(details), headOnly)
                return
            }

            lib.series.firstOrNull { it.id == itemId }?.let { primarySeries ->
                // Merge seasons from all libraries in the same connection in O(N)
                val baseSeasons = primarySeries.episodes.mapTo(mutableSetOf()) { it.season }
                val baseNormTitle = SmbFilenameParser.normalizeSeriesTitleKey(primarySeries.displayTitle)
                val episodeMap = linkedMapOf<Pair<Int, Int>, SmbIndexedEpisode>()
                primarySeries.episodes.forEach { ep -> episodeMap.putIfAbsent(ep.season to ep.episode, ep) }
                var localPoster = primarySeries.localPosterPath
                var localBackdrop = primarySeries.localBackdropPath
                var localLogo = primarySeries.localLogoPath
                var mergedIds = primarySeries.externalIds
                var mergedAny = false
                for (otherLib in index.libraries.values) {
                    for (other in otherLib.series) {
                        if (other.id == primarySeries.id) continue
                        val fastIdMatch = (mergedIds.tmdb != null && mergedIds.tmdb == other.externalIds.tmdb) ||
                            (mergedIds.tvdb != null && mergedIds.tvdb == other.externalIds.tvdb) ||
                            (mergedIds.imdb != null && mergedIds.imdb.equals(other.externalIds.imdb, ignoreCase = true))
                        if (!fastIdMatch) {
                            val otherNorm = SmbFilenameParser.normalizeSeriesTitleKey(other.displayTitle)
                            if (baseNormTitle.isEmpty() || baseNormTitle != otherNorm) continue
                        }
                        val otherSeasons = other.episodes.mapTo(mutableSetOf()) { it.season }
                        if (smbSeriesCanMerge(
                                aIds = mergedIds,
                                aTitle = primarySeries.displayTitle,
                                aYear = primarySeries.displayYear,
                                aSeasons = baseSeasons,
                                bIds = other.externalIds,
                                bTitle = other.displayTitle,
                                bYear = other.displayYear,
                                bSeasons = otherSeasons,
                            )
                        ) {
                            mergedAny = true
                            mergedIds = mergedIds.mergeMissing(other.externalIds)
                            baseSeasons.addAll(otherSeasons)
                            other.episodes.forEach { ep -> episodeMap.putIfAbsent(ep.season to ep.episode, ep) }
                            if (localPoster == null) localPoster = other.localPosterPath
                            if (localBackdrop == null) localBackdrop = other.localBackdropPath
                            if (localLogo == null) localLogo = other.localLogoPath
                        }
                    }
                }
                val combined = if (mergedAny) {
                    primarySeries.copy(
                        externalIds = mergedIds,
                        episodes = episodeMap.values.sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode }),
                        localPosterPath = localPoster,
                        localBackdropPath = localBackdrop,
                        localLogoPath = localLogo,
                    )
                } else {
                    primarySeries
                }
                val episodeDtos = combined.episodes.mapNotNull { ep ->
                    val primaryFile = ep.files.firstOrNull() ?: return@mapNotNull null
                    TailnetHostedEpisodeDto(
                        id = ep.id,
                        season = ep.season,
                        episode = ep.episode,
                        name = ep.title?.takeIf { it.isNotBlank() } ?: "Episode ${ep.episode}",
                        overview = ep.overview,
                        stillUrl = ep.thumbnailUrl,
                        runtimeMinutes = ep.runtimeMinutes,
                        released = ep.airDate,
                        mediaSourceId = primaryFile.relativePath,
                        fileName = primaryFile.fileName,
                        sizeBytes = primaryFile.sizeBytes,
                        subtitles = primaryFile.subtitles.map { sub ->
                            TailnetSubtitleDto(
                                path = sub.relativePath,
                                language = sub.language,
                                title = sub.label,
                            )
                        },
                    )
                }
                val details = TailnetItemDetailsDto(
                    item = combined.toTailnetDto(connId, libId),
                    episodes = episodeDtos,
                    castNames = combined.metadata.cast.map { it.name },
                    directorNames = combined.metadata.directors,
                    status = combined.metadata.status,
                    parsedTitle = combined.parsedTitle,
                    parsedYear = combined.parsedYear,
                    tmdbEnriched = combined.metadata.tmdbEnriched,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                )
                writeJsonResponse(output, 200, "OK", json.encodeToString(details), headOnly)
                return
            }

            for (series in lib.series) {
                val matchedEpisode = series.episodes.firstOrNull { it.id == itemId } ?: continue
                val epFiles = matchedEpisode.files.map { file ->
                    TailnetHostedEpisodeDto(
                        id = matchedEpisode.id,
                        season = matchedEpisode.season,
                        episode = matchedEpisode.episode,
                        name = matchedEpisode.title?.takeIf { it.isNotBlank() } ?: "Episode ${matchedEpisode.episode}",
                        overview = matchedEpisode.overview,
                        stillUrl = matchedEpisode.thumbnailUrl,
                        runtimeMinutes = matchedEpisode.runtimeMinutes,
                        released = matchedEpisode.airDate,
                        mediaSourceId = file.relativePath,
                        fileName = file.fileName,
                        sizeBytes = file.sizeBytes,
                        subtitles = file.subtitles.map { sub ->
                            TailnetSubtitleDto(
                                path = sub.relativePath,
                                language = sub.language,
                                title = sub.label,
                            )
                        },
                    )
                }
                val epDetails = TailnetItemDetailsDto(
                    item = series.toTailnetDto(connId, libId).copy(
                        itemId = matchedEpisode.id,
                        mediaType = "series",
                        name = "${series.displayTitle} S${matchedEpisode.season}E${matchedEpisode.episode}",
                    ),
                    files = epFiles,
                    castNames = series.metadata.cast.map { it.name },
                    directorNames = series.metadata.directors,
                    status = series.metadata.status,
                    parsedTitle = series.parsedTitle,
                    parsedYear = series.parsedYear,
                    tmdbEnriched = series.metadata.tmdbEnriched,
                    libraryName = lib.name,
                    libraryKind = lib.kind,
                )
                writeJsonResponse(output, 200, "OK", json.encodeToString(epDetails), headOnly)
                return
            }
        }

        writeTextResponse(output, 404, "Not Found", "text/plain", "Item not found")
    }

    private fun handleSearch(
        output: BufferedOutputStream,
        query: Map<String, String>,
        headOnly: Boolean,
    ) {
        val searchText = query["query"].orEmpty().trim()
        if (searchText.isEmpty()) {
            writeJsonResponse(output, 200, "OK", "[]", headOnly)
            return
        }
        val kind = ServerMediaKind.fromContentType(query["kind"])
        val connFilter = query["connectionId"]?.takeIf { it.isNotBlank() }
        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 30
        val normQuery = SmbFilenameParser.normalizeTitleKey(searchText)

        val movieResults = mutableListOf<TailnetHostedTitleDto>()
        val matchedSeries = mutableListOf<Triple<String, String, SmbIndexedSeries>>()
        val conns = enabledSmbConnectionsProvider().filter { connFilter == null || it.id == connFilter }
        for (conn in conns) {
            val index = smbIndexProvider(conn.id) ?: continue
            val selectedLibs = conn.selectedLibraries
            for (lib in selectedLibs) {
                val indexedLib = index.libraries[lib.id] ?: continue
                if ((kind == null || kind == ServerMediaKind.MOVIE) && lib.kind != ServerMediaKind.SERIES) {
                    indexedLib.movies.forEach { movie ->
                        val titleKey = SmbFilenameParser.normalizeTitleKey(movie.displayTitle)
                        val parsedKey = SmbFilenameParser.normalizeTitleKey(movie.parsedTitle)
                        val origKey = movie.metadata.originalTitle?.let(SmbFilenameParser::normalizeTitleKey)
                        if (titleKey.contains(normQuery) || parsedKey.contains(normQuery) || (origKey != null && origKey.contains(normQuery))) {
                            movieResults += movie.toTailnetDto(conn.id, lib.id)
                        }
                    }
                }
                if ((kind == null || kind == ServerMediaKind.SERIES) && lib.kind != ServerMediaKind.MOVIE) {
                    indexedLib.series.forEach { series ->
                        val titleKey = SmbFilenameParser.normalizeSeriesTitleKey(series.displayTitle)
                        val parsedKey = SmbFilenameParser.normalizeSeriesTitleKey(series.parsedTitle)
                        val origKey = series.metadata.originalTitle?.let(SmbFilenameParser::normalizeSeriesTitleKey)
                        if (titleKey.contains(normQuery) || parsedKey.contains(normQuery) || (origKey != null && origKey.contains(normQuery))) {
                            matchedSeries += Triple(conn.id, lib.id, series)
                        }
                    }
                }
            }
        }
        val mergedSeries = ArrayList<Triple<String, String, SmbIndexedSeries>>()
        val seasonsByIdx = ArrayList<MutableSet<Int>>()
        val byTmdb = HashMap<Pair<String, Long>, MutableList<Int>>()
        val byTvdb = HashMap<Pair<String, Long>, MutableList<Int>>()
        val byImdb = HashMap<Pair<String, String>, MutableList<Int>>()
        val byTitle = HashMap<Pair<String, String>, MutableList<Int>>()

        fun indexMerged(idx: Int, connId: String, series: SmbIndexedSeries) {
            series.externalIds.tmdb?.let { id ->
                val list = byTmdb.getOrPut(connId to id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            series.externalIds.tvdb?.let { id ->
                val list = byTvdb.getOrPut(connId to id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            series.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                val list = byImdb.getOrPut(connId to id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            val norm = SmbFilenameParser.normalizeSeriesTitleKey(series.displayTitle)
            if (norm.isNotEmpty()) {
                val list = byTitle.getOrPut(connId to norm) { mutableListOf() }
                if (idx !in list) list += idx
            }
        }

        for ((connId, libId, incoming) in matchedSeries) {
            val incSeasons = incoming.episodes.mapTo(mutableSetOf()) { it.season }
            val incNorm = SmbFilenameParser.normalizeSeriesTitleKey(incoming.displayTitle)
            var existingIdx = Int.MAX_VALUE
            fun consider(candidates: List<Int>?) {
                if (candidates == null) return
                for (idx in candidates) {
                    if (idx >= existingIdx) continue
                    val (_, _, ex) = mergedSeries[idx]
                    if (smbSeriesCanMerge(
                            aIds = ex.externalIds,
                            aTitle = ex.displayTitle,
                            aYear = ex.displayYear,
                            aSeasons = seasonsByIdx[idx],
                            bIds = incoming.externalIds,
                            bTitle = incoming.displayTitle,
                            bYear = incoming.displayYear,
                            bSeasons = incSeasons,
                        )
                    ) {
                        existingIdx = idx
                    }
                }
            }
            incoming.externalIds.tmdb?.let { consider(byTmdb[connId to it]) }
            incoming.externalIds.tvdb?.let { consider(byTvdb[connId to it]) }
            incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[connId to it]) }
            if (incNorm.isNotEmpty()) consider(byTitle[connId to incNorm])

            if (existingIdx == Int.MAX_VALUE) {
                val newIdx = mergedSeries.size
                mergedSeries += Triple(connId, libId, incoming)
                seasonsByIdx += incSeasons
                indexMerged(newIdx, connId, incoming)
            } else {
                val (exConnId, exLibId, ex) = mergedSeries[existingIdx]
                val preferIncoming = (!ex.metadata.tmdbEnriched && incoming.metadata.tmdbEnriched) ||
                    (ex.metadata.tmdbEnriched == incoming.metadata.tmdbEnriched && incoming.episodes.size > ex.episodes.size)
                val primary = if (preferIncoming) incoming else ex
                val secondary = if (preferIncoming) ex else incoming
                val combinedEps = (primary.episodes + secondary.episodes)
                    .distinctBy { it.season to it.episode }
                    .sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode })
                val combined = primary.copy(
                    id = ex.id,
                    externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
                    episodes = combinedEps,
                    localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
                    localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
                    localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
                )
                mergedSeries[existingIdx] = Triple(exConnId, exLibId, combined)
                seasonsByIdx[existingIdx].addAll(incSeasons)
                indexMerged(existingIdx, exConnId, combined)
            }
        }
        val results = movieResults + mergedSeries.map { (connId, libId, series) -> series.toTailnetDto(connId, libId) }
        val unique = results.distinctBy { "${it.connectionId}|${it.itemId}" }.take(limit)
        writeJsonResponse(output, 200, "OK", json.encodeToString(unique), headOnly)
    }

    private fun handleBinaryAsset(
        output: BufferedOutputStream,
        query: Map<String, String>,
        isSubtitle: Boolean,
        headOnly: Boolean,
    ) {
        val connId = query["connectionId"].orEmpty()
        val path = query["path"].orEmpty()
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val allowed = if (isSubtitle) SUBTITLE_EXTENSIONS else IMAGE_EXTENSIONS
        if (connId.isBlank() || path.isBlank() || ext !in allowed) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Asset not found")
            return
        }
        val bytes = runBlocking { artBytesProvider(connId, path) }
        if (bytes == null) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Asset not found")
            return
        }
        val contentType = SmbHttpStreamServer.mimeTypeFor(path)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: max-age=300\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        if (!headOnly && bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun handleStream(
        output: BufferedOutputStream,
        query: Map<String, String>,
        rangeHeader: String?,
        headOnly: Boolean,
    ) {
        val connId = query["connectionId"].orEmpty()
        val itemId = query["itemId"].orEmpty()
        val mediaSourceId = query["mediaSourceId"]?.takeIf { it.isNotBlank() }
        val resolved = streamSourceProvider(connId, itemId, mediaSourceId)
        if (resolved == null) {
            writeTextResponse(output, 404, "Not Found", "text/plain", "Stream source not found")
            return
        }
        val (fileName, source) = resolved
        val totalSize = try {
            source.sizeBytes()
        } catch (error: Throwable) {
            log.w(error) { "Failed to query Tailnet stream size for $fileName" }
            writeTextResponse(output, 502, "Bad Gateway", "text/plain", "Bad Gateway")
            return
        }
        val mimeType = SmbHttpStreamServer.mimeTypeFor(fileName)
        if (rangeHeader != null) {
            val parsed = SmbHttpStreamServer.parseByteRange(rangeHeader, totalSize)
            if (parsed == null) {
                val resp = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */").append(totalSize).append("\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }
            serveStreamRange(output, fileName, mimeType, source, 206, "Partial Content", totalSize, parsed.start, parsed.end, headOnly)
        } else {
            val end = if (totalSize > 0L) totalSize - 1L else -1L
            serveStreamRange(output, fileName, mimeType, source, 200, "OK", totalSize, 0L, end, headOnly)
        }
    }

    private fun serveStreamRange(
        output: BufferedOutputStream,
        fileName: String,
        mimeType: String,
        source: SmbRandomAccessSource,
        statusCode: Int,
        statusText: String,
        totalSize: Long,
        start: Long,
        end: Long,
        headOnly: Boolean,
    ) {
        val contentLength = if (end >= start && totalSize > 0L) (end - start + 1L) else 0L
        val responseHeaders = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(mimeType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            if (statusCode == 206 && end >= start) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(totalSize).append("\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        if (headOnly || contentLength <= 0L) {
            output.write(responseHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }
        val reader = try {
            source.openReader()
        } catch (error: Throwable) {
            log.w(error) { "Failed to open SMB reader for Tailnet stream $fileName" }
            writeTextResponse(output, 502, "Bad Gateway", "text/plain", "Bad Gateway")
            return
        }
        reader.use { byteReader ->
            output.write(responseHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()
            val buffer = ByteArray(STREAM_CHUNK_SIZE)
            var offset = start
            var remaining = contentLength
            try {
                while (remaining > 0L) {
                    val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                    val read = byteReader.readAt(offset, buffer, toRead)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    offset += read
                    remaining -= read
                }
                output.flush()
            } catch (_: SocketException) {
            } catch (_: EOFException) {
            } catch (_: IOException) {
            }
        }
    }

    private fun writeJsonResponse(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        body: String,
        headOnly: Boolean,
    ) = writeTextResponse(output, code, reason, "application/json; charset=utf-8", body, headOnly)

    private fun writeTextResponse(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        headOnly: Boolean = false,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        if (!headOnly && bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun SmbIndexedMovie.toTailnetDto(connId: String, libId: String): TailnetHostedTitleDto =
        TailnetHostedTitleDto(
            connectionId = connId,
            libraryId = libId,
            itemId = id,
            mediaType = "movie",
            name = displayTitle,
            posterUrl = metadata.posterUrl,
            localPosterPath = if (metadata.posterUrl == null) localPosterPath else null,
            backdropUrl = metadata.backdropUrl,
            localBackdropPath = if (metadata.backdropUrl == null) localBackdropPath else null,
            logoUrl = metadata.logoUrl,
            localLogoPath = if (metadata.logoUrl == null) localLogoPath else null,
            overview = metadata.overview,
            year = displayYear,
            imdbRating = metadata.rating,
            genres = metadata.genres,
            runtime = metadata.runtimeMinutes,
            externalIds = TailnetExternalIdsDto(
                imdb = externalIds.imdb,
                tmdb = externalIds.tmdb,
                tvdb = externalIds.tvdb?.toString(),
            ),
        )

    private fun SmbIndexedSeries.toTailnetDto(connId: String, libId: String): TailnetHostedTitleDto =
        TailnetHostedTitleDto(
            connectionId = connId,
            libraryId = libId,
            itemId = id,
            mediaType = "series",
            name = displayTitle,
            posterUrl = metadata.posterUrl,
            localPosterPath = if (metadata.posterUrl == null) localPosterPath else null,
            backdropUrl = metadata.backdropUrl,
            localBackdropPath = if (metadata.backdropUrl == null) localBackdropPath else null,
            logoUrl = metadata.logoUrl,
            localLogoPath = if (metadata.logoUrl == null) localLogoPath else null,
            overview = metadata.overview,
            year = displayYear,
            imdbRating = metadata.rating,
            genres = metadata.genres,
            runtime = metadata.runtimeMinutes,
            externalIds = TailnetExternalIdsDto(
                imdb = externalIds.imdb,
                tmdb = externalIds.tmdb,
                tvdb = externalIds.tvdb?.toString(),
            ),
        )

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= MAX_HEADER_LINE_LENGTH) return sb.toString()
            sb.append(b.toChar())
        }
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name()) }.getOrDefault(rawVal)
            result[key] = value
        }
        return result
    }

    companion object {
        private const val MAX_WORKER_THREADS = 8
        private const val OUTPUT_BUFFER_SIZE = 64 * 1024
        private const val STREAM_CHUNK_SIZE = 256 * 1024
        private const val MAX_HEADER_LINE_LENGTH = 8192
        private const val MAX_HEADER_COUNT = 100
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub", "smi")

        val shared: NuvioTailnetHostServer by lazy {
            NuvioTailnetHostServer(
                smbManifestMetaProvider = { connId -> SmbProvider.shared.manifestMetadataWithoutDiskDecode(connId) },
            )
        }
    }
}
