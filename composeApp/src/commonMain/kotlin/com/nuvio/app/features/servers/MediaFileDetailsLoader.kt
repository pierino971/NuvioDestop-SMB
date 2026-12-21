package com.nuvio.app.features.servers

import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.servers.smb.SmbBrowseItem
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.time.Instant

sealed interface MediaFileDetailsRequest {
    data class ServerItem(
        val ref: ServerItemRef,
        val season: Int? = null,
        val episode: Int? = null,
        val fallbackTitle: String? = null,
    ) : MediaFileDetailsRequest

    data class CatalogItem(
        val type: String,
        val metaId: String,
        val videoId: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val title: String? = null,
    ) : MediaFileDetailsRequest

    data class DirectSmbBrowse(
        val connectionId: String,
        val item: SmbBrowseItem,
    ) : MediaFileDetailsRequest

    data class Download(
        val item: DownloadItem,
    ) : MediaFileDetailsRequest
}

/**
 * Strictly O(1), non-blocking availability check safe to call during Compose composition.
 * Never loads SMB indexes from disk or touches the network.
 */
fun canInspectMediaFileDetails(
    id: String?,
    type: String? = null,
    videoId: String? = null,
): Boolean {
    if (ServerItemRef.isServerId(id) || ServerItemRef.isServerId(videoId)) return true
    val hasEnabledServer = ServerRepository.uiState.value.connections.any { connection ->
        connection.enabled && (
            type == null ||
                ServerMediaKind.fromContentType(type)?.let { kind ->
                    connection.selectedLibraries(kind).isNotEmpty()
                } ?: true
            )
    }
    if (hasEnabledServer) return true
    if (!id.isNullOrBlank()) {
        val downloads = DownloadsRepository.uiState.value.items
        if (downloads.any { it.parentMetaId == id || it.videoId == id }) return true
    }
    return false
}

suspend fun loadMediaFileDetails(
    request: MediaFileDetailsRequest,
): List<ServerItemFileDetails> = withContext(Dispatchers.IO) {
    when (request) {
        is MediaFileDetailsRequest.DirectSmbBrowse -> {
            val provider = (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
            listOf(provider.fileDetailsForBrowseItem(request.connectionId, request.item))
        }

        is MediaFileDetailsRequest.Download -> listOf(downloadItemToFileDetails(request.item))

        is MediaFileDetailsRequest.ServerItem -> {
            val loaded = fetchServerFileDetails(request.ref, request.season, request.episode)
            listOfNotNull(loaded)
        }

        is MediaFileDetailsRequest.CatalogItem -> {
            val results = mutableListOf<ServerItemFileDetails>()
            val seenKeys = mutableSetOf<String>()
            fun addUnique(details: ServerItemFileDetails?) {
                if (details == null) return
                val key = "${details.providerName}|${details.serverName}|${details.displayTitle}|${details.files.joinToString(",") { it.relativePath }}"
                if (seenKeys.add(key)) {
                    results += details
                }
            }

            // 1. Direct srv1: videoId or metaId
            val directVideoRef = ServerItemRef.parse(request.videoId)
            val directMetaRef = ServerItemRef.parse(request.metaId)
            when {
                directVideoRef != null -> {
                    val loaded = fetchServerFileDetails(directVideoRef, request.season, request.episode)
                    addUnique(loaded)
                    if (loaded == null && directMetaRef != null && directMetaRef != directVideoRef) {
                        addUnique(fetchServerFileDetails(directMetaRef, request.season, request.episode))
                    }
                }
                directMetaRef != null -> addUnique(fetchServerFileDetails(directMetaRef, request.season, request.episode))
                else -> {
                    val kind = ServerMediaKind.fromContentType(request.type)
                    val connections = ServerRepository.enabledConnections()
                    for (connection in connections) {
                        if (kind != null && !ServerMatcher.shared.supports(connection, kind)) continue
                        val refs = try {
                            val episodeMatchReq = if (request.season != null && request.episode != null) {
                                ServerMatcher.shared.request(
                                    type = request.type,
                                    videoId = request.videoId ?: request.metaId,
                                    season = request.season,
                                    episode = request.episode,
                                )
                            } else {
                                null
                            }
                            when {
                                episodeMatchReq != null -> ServerMatcher.shared.match(connection, episodeMatchReq, forceRefresh = false)
                                else -> ServerMatcher.shared.matchTitle(
                                    connection = connection,
                                    type = request.type,
                                    parentId = request.metaId,
                                    forceRefresh = false,
                                    fallbackName = request.title,
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        for (ref in refs) {
                            addUnique(
                                fetchServerFileDetails(
                                    ref = ref,
                                    season = request.season,
                                    episode = request.episode,
                                ),
                            )
                        }
                    }
                }
            }

            // 2. Matching local downloads (if any)
            val downloads = DownloadsRepository.uiState.value.items.filter { item ->
                val matchesMeta = item.parentMetaId == request.metaId ||
                    (!request.videoId.isNullOrBlank() && item.videoId == request.videoId)
                val matchesSeason = request.season == null || item.seasonNumber == request.season
                val matchesEpisode = request.episode == null || item.episodeNumber == request.episode
                matchesMeta && matchesSeason && matchesEpisode
            }
            downloads.forEach { addUnique(downloadItemToFileDetails(it)) }

            results
        }
    }
}

private suspend fun fetchServerFileDetails(
    ref: ServerItemRef,
    season: Int?,
    episode: Int?,
): ServerItemFileDetails? = try {
    ServerRepository.call(ref.connectionId) { provider, session ->
        provider.fileDetails(session, ref.itemId, season = season, episode = episode)
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    null
}

internal fun downloadItemToFileDetails(item: DownloadItem): ServerItemFileDetails {
    val rawPath = item.localFileUri?.takeIf { it.isNotBlank() } ?: item.fileName
    val normalized = rawPath.replace('\\', '/')
    val folder = if ('/' in normalized) normalized.substringBeforeLast('/') else "/"
    val effectiveSize = item.totalBytes?.takeIf { it > 0L } ?: item.downloadedBytes.takeIf { it > 0L }
    val statusNote = buildString {
        append("Status: ").append(item.status.name)
        if (item.downloadedBytes > 0L && item.totalBytes != null && item.totalBytes > 0L && item.downloadedBytes != item.totalBytes) {
            append(" (").append(formatFileSizeWithBytes(item.downloadedBytes))
                .append(" / ").append(formatFileSizeWithBytes(item.totalBytes)).append(')')
        }
        item.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            append(" · Error: ").append(err)
        }
    }
    return ServerItemFileDetails(
        serverName = item.providerName.ifBlank { "Local Download" },
        providerName = "Download",
        shareOrServerUrl = folder,
        libraryName = "Downloads",
        folderPaths = listOf(folder),
        displayTitle = item.title,
        parsedTitle = item.streamTitle.takeIf { it.isNotBlank() && it != item.title },
        externalIds = TrackingExternalIds(),
        tmdbMatched = null,
        files = listOf(
            ServerFileDetailEntry(
                fileName = item.fileName.ifBlank { normalized.substringAfterLast('/') },
                relativePath = rawPath,
                sizeBytes = effectiveSize,
                lastModifiedEpochMs = item.updatedAtEpochMs.takeIf { it > 0L },
                qualityTags = listOfNotNull(
                    item.streamTitle.takeIf { it.isNotBlank() },
                    item.streamSubtitle?.takeIf { it.isNotBlank() },
                ),
                season = item.seasonNumber,
                episode = item.episodeNumber,
                episodeTitle = item.episodeTitle,
                sidecarSubtitles = item.sourceSubtitles.mapNotNull { sub ->
                    val name = sub.name?.takeIf { it.isNotBlank() } ?: sub.language
                    name.takeIf { it.isNotBlank() }
                },
            ),
        ),
        note = statusNote,
    )
}

fun formatMediaFileDetailsReport(detailsList: List<ServerItemFileDetails>): String = buildString {
    detailsList.forEachIndexed { idx, details ->
        if (idx > 0) appendLine("\n---")
        appendLine("Title: ${details.displayTitle}")
        if (!details.parsedTitle.isNullOrBlank()) {
            val yearSuffix = details.parsedYear?.let { " ($it)" }.orEmpty()
            appendLine("Parsed: ${details.parsedTitle}$yearSuffix")
        }
        appendLine("Server: ${details.serverName} (${details.providerName})")
        if (details.shareOrServerUrl.isNotBlank()) {
            appendLine("Location: ${details.shareOrServerUrl}")
        }
        if (!details.libraryName.isNullOrBlank()) {
            val kindSuffix = details.libraryKind?.let { " [${it.name}]" }.orEmpty()
            appendLine("Library: ${details.libraryName}$kindSuffix")
        }
        if (details.folderPaths.isNotEmpty()) {
            appendLine("Folders: ${details.folderPaths.joinToString(", ")}")
        }
        val idSummary = formatExternalIdsSummary(details.externalIds)
        if (idSummary != null) {
            appendLine("External IDs: $idSummary")
        }
        details.tmdbMatched?.let { matched ->
            appendLine("TMDB Match: ${if (matched) "Matched" else "Not matched on TMDB"}")
        }
        if (details.localArtworkPaths.isNotEmpty()) {
            appendLine("Local Artwork: ${details.localArtworkPaths.joinToString(", ")}")
        }
        details.note?.takeIf { it.isNotBlank() }?.let { note ->
            appendLine("Note: $note")
        }
        appendLine("Files (${details.files.size}):")
        details.files.forEach { file ->
            val epPrefix = if (file.season != null && file.episode != null) {
                "S${file.season.toString().padStart(2, '0')}E${file.episode.toString().padStart(2, '0')} "
            } else {
                ""
            }
            append("  - ").append(epPrefix).append(file.fileName)
            file.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                append(" [").append(formatFileSizeWithBytes(bytes)).append(']')
            }
            appendLine()
            appendLine("    Path: ${file.relativePath}")
            if (file.qualityTags.isNotEmpty()) {
                appendLine("    Tags: ${file.qualityTags.joinToString(" · ")}")
            }
            file.lastModifiedEpochMs?.takeIf { it > 0L }?.let { ts ->
                appendLine("    Modified: ${formatEpochDateTime(ts)}")
            }
            if (file.sidecarSubtitles.isNotEmpty()) {
                appendLine("    Subtitles: ${file.sidecarSubtitles.joinToString(", ")}")
            }
        }
    }
}.trimEnd()

fun formatExternalIdsSummary(ids: TrackingExternalIds): String? =
    listOfNotNull(
        ids.tmdb?.let { "TMDB:$it" },
        ids.imdb?.takeIf { it.isNotBlank() }?.let { "IMDb:$it" },
        ids.tvdb?.takeIf { it.isNotBlank() }?.let { "TVDB:$it" },
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")

fun formatFileSizeWithBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val human = formatHumanReadableBytes(bytes)
    return if (bytes >= 1024L) "$human (${formatGroupedLong(bytes)} bytes)" else human
}

fun formatHumanReadableBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> "${((bytes / tb) * 100.0).roundToInt() / 100.0} TB"
        bytes >= gb -> "${((bytes / gb) * 100.0).roundToInt() / 100.0} GB"
        bytes >= mb -> "${((bytes / mb) * 10.0).roundToInt() / 10.0} MB"
        bytes >= kb -> "${((bytes / kb) * 10.0).roundToInt() / 10.0} KB"
        else -> "$bytes B"
    }
}

fun formatGroupedLong(value: Long): String {
    val raw = value.toString()
    if (raw.length <= 3) return raw
    return buildString(raw.length + raw.length / 3) {
        val rem = raw.length % 3
        for (i in raw.indices) {
            if (i > 0 && (i - rem) % 3 == 0) append(',')
            append(raw[i])
        }
    }
}

fun formatEpochDateTime(epochMs: Long): String = runCatching {
    Instant.fromEpochMilliseconds(epochMs)
        .toString()
        .replace('T', ' ')
        .substringBefore('.')
        .removeSuffix("Z") + " UTC"
}.getOrDefault(epochMs.toString())
