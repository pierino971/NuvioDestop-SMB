package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.PosterShape
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerCapability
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
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackSession
import com.nuvio.app.features.servers.ServerPlaybackTarget
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerTitle
import com.nuvio.app.features.servers.ServerTitleQuery
import com.nuvio.app.features.servers.smb.SmbExternalIds
import com.nuvio.app.features.servers.smb.SmbFilenameParser
import com.nuvio.app.features.servers.smb.smbContentDedupKey
import com.nuvio.app.features.servers.smb.smbSeriesCanMerge
import com.nuvio.app.features.servers.verifiedTitleMatches
import com.nuvio.app.features.settings.AppBrandingRepository
import com.nuvio.app.features.streams.StreamSubtitle
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.time.Clock

internal class TailnetPeerProvider(
    private val proxyServer: TailnetRemoteProxyServer = TailnetRemoteProxyServer.shared,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val sessionLookup: (String) -> ServerSession? = ServerRepository::session,
    private val syncSavedItems: (String, List<LibraryItem>) -> Unit = { connId, items ->
        LibraryRepository.syncServerConnectionItems(connId, items)
    },
    private val removeSavedItems: (String) -> Unit = { connId ->
        LibraryRepository.removeServerConnectionItems(connId)
    },
) : ServerProvider {
    private val json = Json { ignoreUnknownKeys = true }

    override val id: String = TAILNET_PEER_PROVIDER_ID
    override val displayName: String = "Tailscale"
    override val capabilities: Set<ServerCapability> = setOf(
        ServerCapability.SEARCH,
        ServerCapability.EXTERNAL_ID_LOOKUP,
    )
    override val minimumVersion: String
        get() = "${AppBrandingRepository.effectiveAppName()} Tailnet"
    override val syncsWithAccount: Boolean = false
    override val supportsManualAdd: Boolean = false

    override fun catalogVersion(connectionId: String): Long {
        val raw = ServerRepository.tokenFor(connectionId) ?: return 0L
        return runCatching { parseToken(raw).catalogVersion }.getOrDefault(0L)
    }

    override suspend fun libraries(session: ServerSession): List<ServerLibrary> {
        val token = parseToken(session.token)
        val manifest = fetchManifest(token.peerHost, token.servicePort)
        val multipleHosts = manifest.connections.size > 1
        return manifest.connections.flatMap { conn ->
            conn.libraries.map { lib ->
                ServerLibrary(
                    id = encodeCompound(conn.connectionId, lib.id),
                    name = if (multipleHosts) "${conn.name} · ${lib.name}" else lib.name,
                    kind = lib.kind,
                    selected = lib.selected,
                )
            }
        }
    }

    override suspend fun libraryPage(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        val token = parseToken(session.token)
        val (hostedConnId, rawLibId) = decodeCompound(library.id)
        val path = "/v1/tailnet/library?connectionId=${urlEncode(hostedConnId)}" +
            "&libraryId=${urlEncode(rawLibId)}&start=$start&limit=$limit"
        val page: TailnetLibraryPageDto = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 45_000)
        return ServerPage(
            items = page.items.map { it.toServerTitle(session.connection.id, token) },
            totalCount = page.totalCount,
        )
    }

    override suspend fun details(session: ServerSession, itemId: String): ServerItemDetails {
        val token = parseToken(session.token)
        val (hostedConnId, rawItemId) = decodeCompound(itemId)
        val path = "/v1/tailnet/details?connectionId=${urlEncode(hostedConnId)}&itemId=${urlEncode(rawItemId)}"
        val dto: TailnetItemDetailsDto = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 15_000)
        return dto.toServerItemDetails(session.connection.id, hostedConnId, token)
    }

    override suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate> {
        val token = parseToken(session.token)
        val (hostedConnId, rawItemId) = decodeCompound(itemId)
        val path = "/v1/tailnet/details?connectionId=${urlEncode(hostedConnId)}&itemId=${urlEncode(rawItemId)}"
        val dto: TailnetItemDetailsDto = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 15_000)
        return dto.files.map { file ->
            ServerCandidate(
                target = ServerPlaybackTarget(
                    item = ServerItemRef(session.connection.id, encodeCompound(hostedConnId, file.id)),
                    mediaSourceId = file.mediaSourceId,
                ),
                title = file.fileName.ifBlank { dto.item.name },
                description = file.fileName.takeIf { it.isNotBlank() && it != dto.item.name },
                filename = file.fileName.takeIf { it.isNotBlank() },
                sizeBytes = file.sizeBytes.takeIf { it > 0L },
            )
        }
    }

    override suspend fun fileDetails(
        session: ServerSession,
        itemId: String,
        season: Int?,
        episode: Int?,
    ): ServerItemFileDetails? {
        val token = parseToken(session.token)
        val (hostedConnId, rawItemId) = decodeCompound(itemId)
        val path = "/v1/tailnet/details?connectionId=${urlEncode(hostedConnId)}&itemId=${urlEncode(rawItemId)}"
        val dto: TailnetItemDetailsDto = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 15_000)
        val rawEntries = when {
            dto.files.isNotEmpty() -> dto.files
            dto.episodes.isNotEmpty() -> dto.episodes
            else -> emptyList()
        }.filter { entry ->
            val matchesSeason = season == null || entry.season == season || (dto.files.isNotEmpty() && entry.season == 0)
            val matchesEpisode = episode == null || entry.episode == episode || (dto.files.isNotEmpty() && entry.episode == 0)
            matchesSeason && matchesEpisode
        }
        val files = rawEntries.map { entry ->
            val relPath = entry.mediaSourceId.replace('\\', '/').trim('/').ifBlank { entry.fileName }
            val fileName = entry.fileName.ifBlank { relPath.substringAfterLast('/') }
            val ext = fileName.substringAfterLast('.', "").uppercase()
            val quality = SmbFilenameParser.parseQuality(fileName.substringBeforeLast('.'), ext)
            ServerFileDetailEntry(
                fileName = fileName,
                relativePath = relPath,
                sizeBytes = entry.sizeBytes.takeIf { it > 0L },
                qualityTags = listOfNotNull(
                    quality.resolution,
                    quality.hdr,
                    quality.source,
                    quality.videoCodec,
                    quality.audioCodec,
                    quality.container.takeIf { it.isNotBlank() },
                    quality.edition,
                ),
                season = entry.season.takeIf { it > 0 || dto.episodes.isNotEmpty() },
                episode = entry.episode.takeIf { it > 0 || dto.episodes.isNotEmpty() },
                episodeTitle = entry.name.takeIf { it.isNotBlank() && it != dto.item.name },
                sidecarSubtitles = entry.subtitles.map { sub ->
                    val label = sub.title?.takeIf { it.isNotBlank() } ?: sub.language
                    "$label (${sub.path.substringAfterLast('/')})"
                },
            )
        }
        val folders = files.map { entry ->
            val norm = entry.relativePath.replace('\\', '/').trim('/')
            if ('/' in norm) norm.substringBeforeLast('/') else "/"
        }.distinct().sorted()
        val localArt = listOfNotNull(
            dto.item.localPosterPath?.let { "Poster: $it" },
            dto.item.localBackdropPath?.let { "Backdrop: $it" },
            dto.item.localLogoPath?.let { "Logo: $it" },
        )
        return ServerItemFileDetails(
            serverName = session.connection.name,
            providerName = displayName,
            shareOrServerUrl = "tailnet://${token.peerHost}:${token.servicePort}",
            libraryName = dto.libraryName,
            libraryKind = dto.libraryKind,
            folderPaths = folders,
            displayTitle = dto.item.name,
            parsedTitle = dto.parsedTitle,
            parsedYear = dto.parsedYear ?: dto.item.year,
            externalIds = TrackingExternalIds(
                imdb = dto.item.externalIds.imdb,
                tmdb = dto.item.externalIds.tmdb,
                tvdb = dto.item.externalIds.tvdb,
            ),
            tmdbMatched = dto.tmdbEnriched ?: (dto.item.externalIds.tmdb != null),
            localArtworkPaths = localArt,
            files = files,
        )
    }

    override suspend fun preparePlayback(
        session: ServerSession,
        request: ServerPlaybackRequest,
    ): ServerPlaybackSession {
        if (!request.capabilities.allowDirectPlay) {
            throw ServerException(ServerFailure.UNSUPPORTED, "Direct play only")
        }
        val token = parseToken(session.token)
        val (hostedConnId, rawItemId) = decodeCompound(request.target.item.itemId)
        val path = "/v1/tailnet/details?connectionId=${urlEncode(hostedConnId)}&itemId=${urlEncode(rawItemId)}"
        val dto: TailnetItemDetailsDto = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 15_000)
        val selectedFile = dto.files.firstOrNull {
            request.target.mediaSourceId == null || it.mediaSourceId == request.target.mediaSourceId
        } ?: dto.files.firstOrNull()
            ?: throw ServerException(ServerFailure.NOT_FOUND, "No playable Tailnet source found")

        val streamPath = "/v1/tailnet/stream?connectionId=${urlEncode(hostedConnId)}" +
            "&itemId=${urlEncode(rawItemId)}&mediaSourceId=${urlEncode(selectedFile.mediaSourceId)}"
        val streamUrl = proxyServer.buildPeerProxyUrl(token.peerHost, token.servicePort, streamPath)
        val subtitles = selectedFile.subtitles.map { sub ->
            val subPath = "/v1/tailnet/subtitle?connectionId=${urlEncode(hostedConnId)}&path=${urlEncode(sub.path)}"
            StreamSubtitle(
                url = proxyServer.buildPeerProxyUrl(token.peerHost, token.servicePort, subPath),
                language = sub.language,
                name = sub.title,
            )
        }
        return ServerPlaybackSession(
            target = request.target,
            mediaSourceId = selectedFile.mediaSourceId,
            url = streamUrl,
            headers = emptyMap(),
            subtitles = subtitles,
            playSessionId = null,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
    }

    override suspend fun search(
        session: ServerSession,
        kind: ServerMediaKind,
        libraries: List<ServerLibrary>,
        query: String,
        limit: Int,
    ): List<ServerTitle> {
        val token = parseToken(session.token)
        val connIds = libraries.map { decodeCompound(it.id).first }.distinct()
        val connParam = if (connIds.size == 1) "&connectionId=${urlEncode(connIds.first())}" else ""
        val path = "/v1/tailnet/search?query=${urlEncode(query)}&kind=${urlEncode(kind.contentType)}&limit=$limit$connParam"
        val dtos: List<TailnetHostedTitleDto> = fetchJson(token.peerHost, token.servicePort, path, timeoutMs = 15_000)
        return dtos.map { it.toServerTitle(session.connection.id, token) }
    }

    override suspend fun externalIdIndex(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerIndexEntry> {
        val page = libraryPage(session, library, start, limit)
        return ServerPage(
            items = page.items.map { title ->
                val refId = ServerItemRef.parse(title.preview.id)?.itemId ?: title.preview.id
                ServerIndexEntry(
                    itemId = refId,
                    ids = title.externalIds,
                    year = title.preview.releaseInfo?.toIntOrNull(),
                )
            },
            totalCount = page.totalCount,
        )
    }

    override suspend fun lookupTitle(
        session: ServerSession,
        library: ServerLibrary,
        query: ServerTitleQuery,
    ): List<ServerIndexEntry>? {
        val page = externalIdIndex(session, library, 0, 500)
        val idMatches = verifiedTitleMatches(page.items, query)
        if (idMatches.isNotEmpty()) {
            val byId = page.items.associateBy { it.itemId }
            return idMatches.mapNotNull(byId::get)
        }
        return null
    }

    override suspend fun findEpisode(
        session: ServerSession,
        seriesItemId: String,
        season: Int,
        episode: Int,
    ): ServerEpisode? {
        val details = details(session, seriesItemId)
        val matched = details.meta.videos.firstOrNull { it.season == season && it.episode == episode } ?: return null
        val refId = ServerItemRef.parse(matched.id)?.itemId ?: matched.id
        return ServerEpisode(itemId = refId, premiereDate = matched.released)
    }

    suspend fun syncSavedForConnection(connectionId: String) {
        val session = sessionLookup(connectionId)
        if (session == null || !session.connection.enabled) {
            removeSavedItems(connectionId)
            return
        }
        val selectedLibs = session.connection.selectedLibraries
        if (selectedLibs.isEmpty()) {
            removeSavedItems(connectionId)
            return
        }
        val allTitles = mutableListOf<ServerTitle>()
        var succeededLibs = 0
        var failedLibs = 0
        for (lib in selectedLibs) {
            try {
                var start = 0
                while (true) {
                    val page = libraryPage(session, lib, start, 500)
                    allTitles += page.items
                    val loaded = start + page.items.size
                    val total = page.totalCount
                    if (page.items.isEmpty() || (total != null && loaded >= total) || page.items.size < 500) {
                        break
                    }
                    start = loaded
                }
                succeededLibs++
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                failedLibs++
                // Skip failing library without aborting other libraries
            }
        }
        if (succeededLibs == 0 && failedLibs > 0) {
            return
        }
        val movies = mutableListOf<ServerTitle>()
        val mergedSeries = ArrayList<Pair<SmbExternalIds, ServerTitle>>()
        val byTmdb = HashMap<Long, MutableList<Int>>()
        val byTvdb = HashMap<Long, MutableList<Int>>()
        val byImdb = HashMap<String, MutableList<Int>>()
        val byTitle = HashMap<String, MutableList<Int>>()
        val seenMovies = mutableSetOf<String>()
        fun metadataRichness(title: ServerTitle): Int =
            (if (title.externalIds.tmdb != null) 4 else 0) +
                (if (!title.externalIds.imdb.isNullOrBlank()) 2 else 0) +
                (if (!title.preview.poster.isNullOrBlank()) 2 else 0) +
                (if (!title.preview.description.isNullOrBlank()) 1 else 0)

        fun indexSeries(idx: Int, ids: SmbExternalIds, titleName: String) {
            ids.tmdb?.let { id ->
                val list = byTmdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            ids.tvdb?.let { id ->
                val list = byTvdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            ids.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                val list = byImdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            val norm = SmbFilenameParser.normalizeSeriesTitleKey(titleName)
            if (norm.isNotEmpty()) {
                val list = byTitle.getOrPut(norm) { mutableListOf() }
                if (idx !in list) list += idx
            }
        }

        for (title in allTitles) {
            val year = title.preview.releaseInfo?.toIntOrNull()
            val smbIds = SmbExternalIds(
                imdb = title.externalIds.imdb,
                tmdb = title.externalIds.tmdb,
                tvdb = title.externalIds.tvdb?.toLongOrNull(),
            )
            if (title.preview.type == ServerMediaKind.SERIES.contentType) {
                val normTitle = SmbFilenameParser.normalizeSeriesTitleKey(title.preview.name)
                var matchIdx = Int.MAX_VALUE
                fun consider(candidates: List<Int>?) {
                    if (candidates == null) return
                    for (idx in candidates) {
                        if (idx >= matchIdx) continue
                        val (exIds, exTitle) = mergedSeries[idx]
                        if (smbSeriesCanMerge(
                                aIds = exIds,
                                aTitle = exTitle.preview.name,
                                aYear = exTitle.preview.releaseInfo?.toIntOrNull(),
                                aSeasons = emptySet(),
                                bIds = smbIds,
                                bTitle = title.preview.name,
                                bYear = year,
                                bSeasons = emptySet(),
                            )
                        ) {
                            matchIdx = idx
                        }
                    }
                }
                smbIds.tmdb?.let { consider(byTmdb[it]) }
                smbIds.tvdb?.let { consider(byTvdb[it]) }
                smbIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }
                if (normTitle.isNotEmpty()) consider(byTitle[normTitle])

                if (matchIdx == Int.MAX_VALUE) {
                    val newIdx = mergedSeries.size
                    mergedSeries += smbIds to title
                    indexSeries(newIdx, smbIds, title.preview.name)
                } else {
                    val (exIds, exTitle) = mergedSeries[matchIdx]
                    val mergedIds = smbIds.mergeMissing(exIds)
                    if (metadataRichness(title) > metadataRichness(exTitle)) {
                        mergedSeries[matchIdx] = mergedIds to title
                        indexSeries(matchIdx, mergedIds, title.preview.name)
                    } else if (mergedIds != exIds) {
                        mergedSeries[matchIdx] = mergedIds to exTitle
                        indexSeries(matchIdx, mergedIds, exTitle.preview.name)
                    }
                }
            } else {
                val key = smbContentDedupKey(smbIds, title.preview.name, year)
                if (seenMovies.add(key)) {
                    movies += title
                }
            }
        }
        val savedAt = nowMs()
        val libraryItems = (movies + mergedSeries.map { it.second }).map { title ->
            val p = title.preview
            LibraryItem(
                id = p.id,
                type = p.type,
                name = p.name,
                poster = p.poster,
                banner = p.banner,
                logo = p.logo,
                description = null,
                releaseInfo = p.releaseInfo,
                imdbRating = p.imdbRating,
                genres = p.genres,
                posterShape = p.posterShape,
                imdbId = title.externalIds.imdb,
                tmdbId = title.externalIds.tmdb?.toInt(),
                traktId = title.externalIds.trakt?.toInt(),
                rawPosterUrl = p.rawPosterUrl,
                landscapePoster = p.landscapePoster,
                savedAtEpochMs = savedAt,
            )
        }
        syncSavedItems(connectionId, libraryItems)
    }

    internal suspend fun fetchManifest(peerHost: String, servicePort: Int = TAILNET_SERVICE_PORT): TailnetManifestDto =
        fetchJson(peerHost, servicePort, "/v1/tailnet/manifest")

    private suspend inline fun <reified T> fetchJson(
        peerHost: String,
        servicePort: Int,
        pathAndQuery: String,
        timeoutMs: Int = 8_000,
    ): T = withContext(Dispatchers.IO) {
        val (status, body) = try {
            proxyServer.httpGet(peerHost, servicePort, pathAndQuery, timeoutMs = timeoutMs)
        } catch (error: Throwable) {
            throw ServerException(ServerFailure.UNREACHABLE, error.message)
        }
        if (status == 404) {
            throw ServerException(ServerFailure.NOT_FOUND, body)
        }
        if (status !in 200..299) {
            throw ServerException(ServerFailure.FAILED, "Tailnet peer returned HTTP $status")
        }
        json.decodeFromString(body)
    }

    private fun parseToken(raw: String): TailnetPeerTokenDto =
        runCatching { json.decodeFromString<TailnetPeerTokenDto>(raw) }
            .getOrElse { throw ServerException(ServerFailure.AUTH_REQUIRED, "Invalid Tailnet connection token") }

    private fun TailnetHostedTitleDto.toServerTitle(
        remoteConnId: String,
        token: TailnetPeerTokenDto,
    ): ServerTitle {
        val poster = resolveImageUrl(token, connectionId, posterUrl, localPosterPath)
        val banner = resolveImageUrl(token, connectionId, backdropUrl, localBackdropPath)
        val logo = resolveImageUrl(token, connectionId, logoUrl, localLogoPath)
        return ServerTitle(
            preview = MetaPreview(
                id = ServerItemRef(remoteConnId, encodeCompound(connectionId, itemId)).encode(),
                type = mediaType,
                name = name,
                poster = poster,
                banner = banner,
                logo = logo,
                posterShape = PosterShape.Poster,
                description = overview,
                releaseInfo = year?.toString(),
                imdbRating = imdbRating?.let { ((it * 10).toInt() / 10.0).toString() },
                genres = genres,
                rawPosterUrl = poster,
                landscapePoster = banner,
                rawLandscapePosterUrl = banner,
                runtime = runtime?.let { "${it}m" },
            ),
            externalIds = TrackingExternalIds(
                imdb = externalIds.imdb,
                tmdb = externalIds.tmdb,
                tvdb = externalIds.tvdb,
            ),
        )
    }

    private fun TailnetItemDetailsDto.toServerItemDetails(
        remoteConnId: String,
        hostedConnId: String,
        token: TailnetPeerTokenDto,
    ): ServerItemDetails {
        val preview = item.toServerTitle(remoteConnId, token)
        val meta = MetaDetails(
            id = preview.preview.id,
            type = item.mediaType,
            name = item.name,
            imdbId = item.externalIds.imdb,
            poster = preview.preview.poster,
            background = preview.preview.banner,
            logo = preview.preview.logo,
            description = item.overview,
            releaseInfo = item.year?.toString(),
            status = status,
            imdbRating = preview.preview.imdbRating,
            runtime = preview.preview.runtime,
            genres = item.genres,
            director = directorNames,
            cast = castNames.map { com.nuvio.app.features.details.MetaPerson(name = it) },
            videos = episodes.map { ep ->
                MetaVideo(
                    id = ServerItemRef(remoteConnId, encodeCompound(hostedConnId, ep.id)).encode(),
                    title = ep.name,
                    released = ep.released,
                    thumbnail = ep.stillUrl ?: preview.preview.banner,
                    season = ep.season,
                    episode = ep.episode,
                    overview = ep.overview,
                    runtime = ep.runtimeMinutes,
                )
            },
        )
        return ServerItemDetails(
            meta = meta,
            externalIds = preview.externalIds,
        )
    }

    private fun resolveImageUrl(
        token: TailnetPeerTokenDto,
        hostedConnId: String,
        remoteUrl: String?,
        localPath: String?,
    ): String? {
        if (!remoteUrl.isNullOrBlank()) return remoteUrl
        if (!localPath.isNullOrBlank()) {
            val path = "/v1/tailnet/art?connectionId=${urlEncode(hostedConnId)}&path=${urlEncode(localPath)}"
            return proxyServer.buildPeerProxyUrl(token.peerHost, token.servicePort, path)
        }
        return null
    }

    internal companion object {
        val shared: TailnetPeerProvider by lazy { TailnetPeerProvider() }

        internal fun encodeCompound(hostedConnId: String, rawId: String): String =
            "$hostedConnId|$rawId"

        internal fun decodeCompound(compound: String): Pair<String, String> {
            val idx = compound.indexOf('|')
            if (idx <= 0) return "" to compound
            return compound.substring(0, idx) to compound.substring(idx + 1)
        }

        private fun urlEncode(value: String): String =
            TailnetRemoteProxyServer.urlEncode(value)
    }
}
