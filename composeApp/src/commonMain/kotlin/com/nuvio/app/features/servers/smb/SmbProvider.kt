package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerCapability
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerEpisode
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerIndexEntry
import com.nuvio.app.features.servers.ServerItemDetails
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPage
import com.nuvio.app.features.servers.ServerPlayMethod
import com.nuvio.app.features.servers.ServerPlaybackEvent
import com.nuvio.app.features.servers.ServerPlaybackEventType
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackSession
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerSignIn
import com.nuvio.app.features.servers.ServerTitle
import com.nuvio.app.features.servers.ServerTitleQuery
import com.nuvio.app.features.servers.tailscale.TailnetPlatformService
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val connectionGenerations = mutableMapOf<String, Long>()
    private val connectionAuthFingerprints = mutableMapOf<String, String>()
    private val memoryIndexes = mutableMapOf<String, SmbConnectionIndex>()
    private val syncedSavedConnections = mutableSetOf<String>()
    private val playbackTokens = mutableMapOf<String, Pair<String, List<String>>>()
    private val localArtUrls = mutableMapOf<String, String>()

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
        return libraries.map { library ->
            val currentPath = normalizeSmbRelativePath(library.id)
            when {
                currentPath.equals(targetPath, ignoreCase = true) -> library.copy(selected = selected)
                selected && smbPathsOverlap(currentPath, targetPath) -> library.copy(selected = false)
                else -> library
            }
        }
    }

    override fun catalogVersion(connectionId: String): Long =
        indexSummary(connectionId)?.indexedAtEpochMs ?: 0L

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

    fun discoverNetworkServers(timeoutMs: Long = 2_000L): Flow<List<DiscoveredSmbServer>> =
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
            val configured = credentials.customFolders.map { folder ->
                ServerLibrary(
                    id = normalizeSmbRelativePath(folder.path),
                    name = folder.name.ifBlank {
                        folder.path.substringAfterLast('/').ifBlank { location.defaultLibraryName }
                    },
                    kind = folder.kind,
                    selected = folder.selected,
                )
            }
            // If the user currently has the share root selected (either at sign-in or via Settings), don't duplicate child folders.
            val currentSelectionById = session.connection.libraries.associate {
                normalizeSmbRelativePath(it.id).lowercase() to it.selected
            }
            val effectiveRootSelected = currentSelectionById[""] ?: configured.firstOrNull { it.id.isEmpty() }?.selected ?: false
            if (effectiveRootSelected) return configured

            val configuredIds = configured.mapTo(mutableSetOf()) { it.id.lowercase() }
            val nonRootKnownIds = (configuredIds + currentSelectionById.keys).filter { it.isNotEmpty() }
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
        val indexed = ensureLibraryIndexed(session, library, forceRefresh = false)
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

    override suspend fun preparePlayback(
        session: ServerSession,
        request: ServerPlaybackRequest,
    ): ServerPlaybackSession {
        requireSupported()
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
     * Cleans stale SMB caches (removed/disabled connections and unselected libraries) and
     * re-verifies reachable enabled shares so deleted files are pruned without wiping valid items.
     */
    suspend fun cleanStaleData(activeConnections: List<ServerConnection>): Int {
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
            runCatching { indexStorageWrite(id, null) }
            _summaries.update { it - id }
        }

        var cleanedCount = staleConnectionIds.size
        if (!transport.isSupported) return cleanedCount

        for (connection in enabledSmbConnections) {
            val session = ServerRepository.session(connection.id) ?: continue
            val selectedIds = connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val existing = loadOrCreateIndex(connection.id)
            val staleLibKeys = existing.libraries.keys - selectedIds
            if (staleLibKeys.isNotEmpty()) {
                val pruned = existing.copy(libraries = existing.libraries.filterKeys { it in selectedIds })
                saveIndex(connection.id, pruned, selectedIds)
                syncIndexToSavedIfEnabled(session, pruned)
                cleanedCount += staleLibKeys.size
            }
            if (selectedIds.isNotEmpty()) {
                runCatching {
                    ensureAllSelectedLibrariesIndexed(session, forceRefresh = true)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    // Keep valid cached items if the share is temporarily offline during Clean.
                    log.w(err) { "Skipping live SMB clean for offline share ${connection.id}" }
                }
            }
        }
        return cleanedCount
    }

    /**
     * Computes deduplicated SMB episode and file counts across [connections] so overlapping shares
     * or multiple connections pointing to the same physical disk/folder are never double-counted.
     */
    fun unifiedStatsFor(
        connections: List<ServerConnection>,
        savedConnectionIds: Set<String>,
    ): SmbIndexSummary {
        val seenMovies = mutableSetOf<String>()
        val seenSeries = mutableSetOf<String>()
        val seenEpisodes = mutableSetOf<String>()
        val seenFiles = mutableSetOf<String>()
        var latestIndexedAt: Long? = null

        val smbConnections = connections.filter { it.enabled && it.providerId == ID && it.id in savedConnectionIds }
        for (connection in smbConnections) {
            val index = synchronized(lock) { memoryIndexes[connection.id] }
            if (index == null) {
                val summary = _summaries.value[connection.id] ?: continue
                repeat(summary.movieCount) { seenMovies += "summary:${connection.id}:m:$it" }
                repeat(summary.seriesCount) { seenSeries += "summary:${connection.id}:s:$it" }
                repeat(summary.episodeCount) { seenEpisodes += "summary:${connection.id}:e:$it" }
                repeat(summary.fileCount) { seenFiles += "summary:${connection.id}:f:$it" }
                summary.indexedAtEpochMs?.let { ts ->
                    if (latestIndexedAt == null || ts > latestIndexedAt!!) latestIndexedAt = ts
                }
                continue
            }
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

            val selectedIds = connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val activeLibs = if (selectedIds.isNotEmpty()) {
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
            movieCount = seenMovies.size,
            seriesCount = seenSeries.size,
            episodeCount = seenEpisodes.size,
            fileCount = seenFiles.size,
            indexedAtEpochMs = latestIndexedAt,
        )
    }

    fun indexSummary(connectionId: String): SmbIndexSummary? {
        _summaries.value[connectionId]?.let { return it }
        val loaded = loadIndexFromCache(connectionId) ?: return null
        val selectedIds = ServerRepository.connection(connectionId)
            ?.selectedLibraries
            ?.mapTo(mutableSetOf()) { it.id }
            ?.takeIf { it.isNotEmpty() }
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
        val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull() ?: return
        if (!credentials.autoAddToSaved) {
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
            val current = loadOrCreateIndex(connectionId)
            val selectedIds = latestConn.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val pruned = if (selectedIds.isNotEmpty() && current.libraries.keys.any { it !in selectedIds }) {
                current.copy(libraries = current.libraries.filterKeys { it in selectedIds }).also {
                    saveIndex(connectionId, it, selectedIds)
                }
            } else {
                current
            }
            if (pruned.libraries.isNotEmpty()) {
                _summaries.update { it + (connectionId to pruned.summary(selectedIds.takeIf { s -> s.isNotEmpty() })) }
                syncIndexToSavedIfEnabled(latestSession, pruned)
            } else {
                removeSavedItems(connectionId)
            }
        }
    }

    suspend fun syncAllEnabledConnectionsToSaved() {
        if (!transport.isSupported) return
        val enabledSmb = ServerRepository.enabledConnections().filter { it.providerId == ID }
        for (connection in enabledSmb) {
            val session = ServerRepository.session(connection.id) ?: continue
            val current = loadOrCreateIndex(connection.id)
            val selectedIds = connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            val alreadySynced = synchronized(lock) { connection.id in syncedSavedConnections }
            if (current.libraries.isNotEmpty()) {
                _summaries.update { it + (connection.id to current.summary(selectedIds.takeIf { s -> s.isNotEmpty() })) }
                if (!alreadySynced) {
                    syncIndexToSavedIfEnabled(session, current)
                }
            } else if (connection.selectedLibraries.isNotEmpty()) {
                val credentials = runCatching { SmbCredentials.decode(session.token) }.getOrNull()
                if (credentials?.autoAddToSaved == true) {
                    runCatching {
                        ensureAllSelectedLibrariesIndexed(session, forceRefresh = false)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        log.w(err) { "Auto-indexing SMB connection ${connection.id} for Saved library failed" }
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

    suspend fun reindex(connectionId: String): SmbIndexSummary {
        requireSupported()
        val session = ServerRepository.session(connectionId)
            ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val startedGeneration = generationOf(connectionId)
        val index = ensureAllSelectedLibrariesIndexed(session, forceRefresh = true)
        if (generationOf(connectionId) == startedGeneration) {
            ServerRepository.notifyIndexUpdated()
        }
        val selectedIds = session.connection.selectedLibraries
            .mapTo(mutableSetOf()) { it.id }
            .takeIf { it.isNotEmpty() }
        return index.summary(selectedIds)
    }

    internal suspend fun ensureLibraryIndexed(
        session: ServerSession,
        library: ServerLibrary,
        forceRefresh: Boolean,
    ): SmbIndexedLibrary {
        val connectionId = session.connection.id
        val startedGeneration = generationOf(connectionId)
        val mutex = mutexFor(connectionId)
        if (!forceRefresh) {
            val cachedIndex = loadOrCreateIndex(connectionId)
            val cachedLib = cachedIndex.libraries[library.id]
            if (cachedLib != null && cachedLib.kind == library.kind) {
                val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
                if (needsSavedSync && generationOf(connectionId) == startedGeneration) {
                    syncIndexToSavedIfEnabled(session, cachedIndex)
                }
                return cachedLib
            }
        }
        return mutex.withLock {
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
            val selectedIds = session.connection.selectedLibraries.mapTo(mutableSetOf()) { it.id }
            var lastProgressEmitMs = 0L
            var lastProgressPhase: SmbIndexPhase? = null
            _indexFailures.update { it - connectionId }
            try {
                val updatedLibrary = indexer.indexLibrary(
                    connectionId = connectionId,
                    location = location,
                    credentials = credentials,
                    library = library,
                    previous = existing,
                    forceRefresh = forceRefresh,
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
                    onScanComplete = { scannedLibrary ->
                        if (generationOf(connectionId) == startedGeneration) {
                            val latest = loadOrCreateIndex(connectionId)
                            val progressiveIndex = latest.copy(
                                indexedAtEpochMs = nowMs(),
                                libraries = latest.libraries + (library.id to scannedLibrary),
                            )
                            saveIndex(connectionId, progressiveIndex, selectedIds.takeIf { it.isNotEmpty() })
                            syncIndexToSavedIfEnabled(session, progressiveIndex)
                            ServerRepository.notifyIndexUpdated()
                        }
                    },
                )
                if (generationOf(connectionId) == startedGeneration) {
                    val latest = loadOrCreateIndex(connectionId)
                    val updatedIndex = latest.copy(
                        indexedAtEpochMs = nowMs(),
                        libraries = latest.libraries + (library.id to updatedLibrary),
                    )
                    saveIndex(connectionId, updatedIndex, selectedIds.takeIf { it.isNotEmpty() })
                    syncIndexToSavedIfEnabled(session, updatedIndex)
                    ServerRepository.notifyIndexUpdated()
                }
                updatedLibrary
            } catch (error: Throwable) {
                if (error !is CancellationException) {
                    val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                    _indexFailures.update { it + (connectionId to failure) }
                }
                throw error
            } finally {
                _progress.update { it - connectionId }
            }
        }
    }

    private suspend fun ensureAllSelectedLibrariesIndexed(
        session: ServerSession,
        forceRefresh: Boolean,
    ): SmbConnectionIndex {
        val connectionId = session.connection.id
        val startedGeneration = generationOf(connectionId)
        val selected = session.connection.selectedLibraries
        val selectedIds = selected.mapTo(mutableSetOf()) { it.id }
        val current = loadOrCreateIndex(connectionId)
        val needsScan = forceRefresh || selected.any { lib ->
            val cached = current.libraries[lib.id]
            cached == null || cached.kind != lib.kind
        }
        if (!needsScan) {
            val needsSavedSync = synchronized(lock) { connectionId !in syncedSavedConnections }
            if (needsSavedSync && current.libraries.isNotEmpty() && generationOf(connectionId) == startedGeneration) {
                syncIndexToSavedIfEnabled(session, current)
            }
            return current
        }

        val mutex = mutexFor(connectionId)
        if (!forceRefresh && mutex.isLocked && current.libraries.isNotEmpty()) {
            return current
        }
        return mutex.withLock {
            var index = loadOrCreateIndex(connectionId)
            val location = SmbLocation.parse(session.connection.address).location
            val credentials = SmbCredentials.decode(session.token)
            var lastProgressEmitMs = 0L
            var lastProgressPhase: SmbIndexPhase? = null
            _indexFailures.update { it - connectionId }
            try {
                val hadStaleLibraries = index.libraries.keys.any { it !in selectedIds }
                val updatedLibs = index.libraries
                    .filterKeys { it in selectedIds }
                    .toMutableMap()
                var scannedAnyLibrary = false
                for (library in selected) {
                    if (generationOf(connectionId) != startedGeneration) break
                    val existing = updatedLibs[library.id]
                    if (!forceRefresh && existing != null && existing.kind == library.kind) continue
                    val scanned = indexer.indexLibrary(
                        connectionId = connectionId,
                        location = location,
                        credentials = credentials,
                        library = library,
                        previous = existing,
                        forceRefresh = forceRefresh,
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
                        onScanComplete = { scannedPartial ->
                            if (generationOf(connectionId) == startedGeneration) {
                                updatedLibs[library.id] = scannedPartial
                                index = index.copy(
                                    indexedAtEpochMs = nowMs(),
                                    libraries = updatedLibs.toMap(),
                                )
                                saveIndex(connectionId, index, selectedIds.takeIf { it.isNotEmpty() }, notifyTailnet = false)
                                syncIndexToSavedIfEnabled(session, index)
                                ServerRepository.notifyIndexUpdated()
                            }
                        },
                    )
                    scannedAnyLibrary = true
                    updatedLibs[library.id] = scanned
                    index = index.copy(
                        indexedAtEpochMs = nowMs(),
                        libraries = updatedLibs.toMap(),
                    )
                    if (generationOf(connectionId) == startedGeneration) {
                        saveIndex(connectionId, index, selectedIds.takeIf { it.isNotEmpty() }, notifyTailnet = false)
                        syncIndexToSavedIfEnabled(session, index)
                    }
                }
                if (generationOf(connectionId) == startedGeneration) {
                    if (!scannedAnyLibrary && hadStaleLibraries) {
                        index = index.copy(
                            indexedAtEpochMs = nowMs(),
                            libraries = updatedLibs.toMap(),
                        )
                        saveIndex(connectionId, index, selectedIds.takeIf { it.isNotEmpty() }, notifyTailnet = true)
                        syncIndexToSavedIfEnabled(session, index)
                        ServerRepository.notifyIndexUpdated()
                    } else if (scannedAnyLibrary) {
                        TailnetPlatformService.onLocalSmbChanged()
                        ServerRepository.notifyIndexUpdated()
                    }
                }
                index
            } catch (error: Throwable) {
                if (error !is CancellationException) {
                    val failure = (error as? ServerException)?.failure ?: ServerFailure.FAILED
                    _indexFailures.update { it + (connectionId to failure) }
                }
                throw error
            } finally {
                _progress.update { it - connectionId }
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
        if (localArtPaths.isNotEmpty()) {
            val location = SmbLocation.parse(session.connection.address).location
            val credentials = SmbCredentials.decode(session.token)
            for (artPath in localArtPaths.distinct()) {
                val cacheKey = "$connectionId|$artPath"
                val existing = synchronized(lock) { localArtUrls[cacheKey] }
                if (existing == null) {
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
                        synchronized(lock) { localArtUrls[cacheKey] = handle.url }
                    }
                }
            }
        }
        return SmbMapper(connectionId = connectionId) { localPath ->
            if (localPath.isNullOrBlank()) return@SmbMapper null
            val cacheKey = "$connectionId|$localPath"
            synchronized(lock) { localArtUrls[cacheKey] }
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
        val decoded = try {
            if (useStreamingIndexRead) {
                SmbIndexStorage.readIndex(connectionId, json)
            } else {
                val raw = indexStorageRead(connectionId) ?: return null
                json.decodeFromString(SmbConnectionIndex.serializer(), raw)
            }
        } catch (err: Throwable) {
            log.w { "Discarding unreadable SMB index cache for $connectionId: ${err.message}" }
            null
        }?.takeIf { it.version == SMB_INDEX_VERSION } ?: return null
        synchronized(lock) { memoryIndexes[connectionId] = decoded }
        val selectedIds = ServerRepository.connection(connectionId)
            ?.selectedLibraries
            ?.mapTo(mutableSetOf()) { it.id }
            ?.takeIf { it.isNotEmpty() }
        _summaries.update { it + (connectionId to decoded.summary(selectedIds)) }
        return decoded
    }

    private fun saveIndex(
        connectionId: String,
        index: SmbConnectionIndex,
        selectedLibraryIds: Set<String>? = null,
        notifyTailnet: Boolean = true,
    ) {
        synchronized(lock) { memoryIndexes[connectionId] = index }
        _summaries.update { it + (connectionId to index.summary(selectedLibraryIds)) }
        try {
            if (useStreamingIndexWrite) {
                SmbIndexStorage.writeIndex(connectionId, index, json)
            } else {
                indexStorageWrite(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), index))
            }
        } catch (err: Throwable) {
            log.w { "Failed to persist SMB index for $connectionId: ${err.message}" }
        }
        if (notifyTailnet) {
            TailnetPlatformService.onLocalSmbChanged()
        }
    }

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
        private const val PROGRESS_THROTTLE_MS = 120L
        private val DEFAULT_INDEX_READ: (String) -> String? = { SmbIndexStorage.read(it) }
        private val DEFAULT_INDEX_WRITE: (String, String?) -> Unit = { id, raw -> SmbIndexStorage.write(id, raw) }
        val shared: SmbProvider by lazy { SmbProvider() }
    }
}
