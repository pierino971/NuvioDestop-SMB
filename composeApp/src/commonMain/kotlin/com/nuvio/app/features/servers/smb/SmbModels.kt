package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val SMB_DEFAULT_PORT = 445
internal const val SMB_INDEX_VERSION = 3
internal const val SMB_NEGATIVE_CACHE_EPOCH = 1

@Serializable
internal data class SmbLocation(
    val host: String,
    val port: Int = SMB_DEFAULT_PORT,
    val share: String,
    val basePath: String = "",
) {
    val canonicalUrl: String
        get() = buildString {
            append("smb://")
            if (':' in host) {
                append('[').append(host).append(']')
            } else {
                append(host)
            }
            if (port != SMB_DEFAULT_PORT) {
                append(':')
                append(port)
            }
            append('/')
            append(share)
            if (basePath.isNotEmpty()) {
                append('/')
                append(basePath)
            }
        }

    val serverId: String
        get() = buildString {
            if (':' in host) {
                append('[').append(host.lowercase()).append(']')
            } else {
                append(host.lowercase())
            }
            append(':')
            append(port)
            append('/')
            append(share.lowercase())
            if (basePath.isNotEmpty()) {
                append('/')
                append(basePath.lowercase())
            }
        }

    val defaultDisplayName: String
        get() = displayNameForHost(null)

    fun displayNameForHost(hostLabel: String?): String {
        val resolvedHost = hostLabel
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals(host, ignoreCase = true) }
            ?: host
        val target = if (basePath.isNotEmpty()) "$share / $basePath" else share
        return "$resolvedHost · $target"
    }

    val defaultLibraryName: String
        get() = if (basePath.isNotEmpty()) {
            basePath.substringAfterLast('/')
        } else {
            share
        }

    fun resolveSharePath(relativePath: String): String {
        val normalized = normalizeSmbRelativePath(relativePath)
        return when {
            basePath.isEmpty() -> normalized
            normalized.isEmpty() -> basePath
            else -> "$basePath/$normalized"
        }
    }

    companion object {
        fun parseHostOnly(rawAddress: String): SmbHostTarget? {
            val parts = decomposeRawAddress(rawAddress) ?: return null
            if (parts.segments.isNotEmpty()) return null
            val (host, port) = runCatching { parseHostPort(parts.hostPort) }.getOrNull() ?: return null
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '\\' }) return null
            return SmbHostTarget(
                host = host,
                port = port,
                embeddedDomain = parts.embeddedDomain,
                embeddedUsername = parts.embeddedUsername,
                embeddedPassword = parts.embeddedPassword,
            )
        }

        fun parse(rawAddress: String): SmbParsedAddress {
            val parts = decomposeRawAddress(rawAddress)
                ?: throw ServerException(ServerFailure.NOT_FOUND, "Invalid SMB address")

            val (host, port) = parseHostPort(parts.hostPort)
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '\\' }) {
                throw ServerException(ServerFailure.NOT_FOUND, "Invalid SMB host")
            }

            val segments = parts.segments
            if (segments.isEmpty()) {
                throw ServerException(ServerFailure.NOT_FOUND, "SMB address must include a share name")
            }
            if (segments.any { it == "." || it == ".." }) {
                throw ServerException(ServerFailure.NOT_FOUND, "Invalid path segment in SMB address")
            }

            val share = segments.first()
            val basePath = segments.drop(1).joinToString("/")

            return SmbParsedAddress(
                location = SmbLocation(
                    host = host,
                    port = port,
                    share = share,
                    basePath = basePath,
                ),
                embeddedUsername = parts.embeddedUsername,
                embeddedPassword = parts.embeddedPassword,
                embeddedDomain = parts.embeddedDomain,
            )
        }

        private data class DecomposedAddress(
            val hostPort: String,
            val segments: List<String>,
            val embeddedDomain: String,
            val embeddedUsername: String,
            val embeddedPassword: String,
        )

        private fun decomposeRawAddress(rawAddress: String): DecomposedAddress? {
            val trimmed = rawAddress.trim().let { raw ->
                if (raw.length >= 2 && ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith('\'') && raw.endsWith('\'')))) {
                    raw.substring(1, raw.length - 1).trim()
                } else {
                    raw
                }
            }
            if (trimmed.isEmpty()) return null

            val isUncPath = trimmed.startsWith("\\\\")
            val isUrlScheme = trimmed.startsWith("smb://", ignoreCase = true) ||
                trimmed.startsWith("cifs://", ignoreCase = true) ||
                trimmed.startsWith("smb:\\\\", ignoreCase = true) ||
                trimmed.startsWith("cifs:\\\\", ignoreCase = true) ||
                trimmed.startsWith("smb:/", ignoreCase = true) ||
                trimmed.startsWith("cifs:/", ignoreCase = true)
            val withoutScheme = when {
                trimmed.startsWith("smb://", ignoreCase = true) -> trimmed.substring(6)
                trimmed.startsWith("cifs://", ignoreCase = true) -> trimmed.substring(7)
                trimmed.startsWith("smb:\\\\", ignoreCase = true) -> trimmed.substring(6)
                trimmed.startsWith("cifs:\\\\", ignoreCase = true) -> trimmed.substring(7)
                trimmed.startsWith("smb:/", ignoreCase = true) -> trimmed.substring(5)
                trimmed.startsWith("cifs:/", ignoreCase = true) -> trimmed.substring(6)
                trimmed.startsWith("\\\\") -> trimmed.substring(2)
                trimmed.startsWith("//") -> trimmed.substring(2)
                else -> trimmed
            }.trimStart('/', '\\')

            if (withoutScheme.isEmpty()) return null

            val atIndex = if (isUncPath) {
                // Windows UNC paths (\\host\share\...) never carry URL userinfo; '@' belongs to share/folder names.
                -1
            } else {
                val firstForwardSlash = withoutScheme.indexOf('/')
                val authorityCandidate = if (firstForwardSlash >= 0) withoutScheme.substring(0, firstForwardSlash) else withoutScheme
                val candidateAt = authorityCandidate.lastIndexOf('@')
                if (candidateAt < 0) {
                    -1
                } else {
                    val beforeAt = authorityCandidate.substring(0, candidateAt)
                    val backslashCount = beforeAt.count { it == '\\' }
                    // Allow DOMAIN\user@host (at most one '\' before '@') only when the prefix before '\' is not a host IP.
                    if (backslashCount > 1) {
                        -1
                    } else if (backslashCount == 1) {
                        val beforeSlash = beforeAt.substringBefore('\\')
                        if (IPV4_HOST_REGEX.matches(beforeSlash)) -1 else candidateAt
                    } else {
                        candidateAt
                    }
                }
            }

            var embeddedDomain = ""
            var embeddedUsername = ""
            var embeddedPassword = ""

            val hostAndPath = if (atIndex >= 0) {
                val userInfo = withoutScheme.substring(0, atIndex)
                val colonIndex = userInfo.indexOf(':')
                val rawUser = if (colonIndex >= 0) {
                    embeddedPassword = if (isUrlScheme) percentDecode(userInfo.substring(colonIndex + 1)) else userInfo.substring(colonIndex + 1)
                    if (isUrlScheme) percentDecode(userInfo.substring(0, colonIndex)) else userInfo.substring(0, colonIndex)
                } else {
                    if (isUrlScheme) percentDecode(userInfo) else userInfo
                }
                val (dom, usr) = splitDomainAndUser(rawUser)
                embeddedDomain = dom
                embeddedUsername = usr
                withoutScheme.substring(atIndex + 1).replace('\\', '/')
            } else {
                withoutScheme.replace('\\', '/')
            }

            val firstSlash = hostAndPath.indexOf('/')
            val hostPort = if (firstSlash >= 0) hostAndPath.substring(0, firstSlash) else hostAndPath
            val pathPart = if (firstSlash >= 0) hostAndPath.substring(firstSlash + 1) else ""

            val segments = pathPart.split('/')
                .map { segment -> (if (isUrlScheme) percentDecode(segment) else segment).trim() }
                .filter { it.isNotEmpty() }

            return DecomposedAddress(
                hostPort = hostPort,
                segments = segments,
                embeddedDomain = embeddedDomain,
                embeddedUsername = embeddedUsername,
                embeddedPassword = embeddedPassword,
            )
        }

        private val IPV4_HOST_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}(:\d{1,5})?$""")

        private fun parseHostPort(hostPort: String): Pair<String, Int> {
            val trimmed = hostPort.trim()
            if (trimmed.isEmpty()) throw ServerException(ServerFailure.NOT_FOUND, "Missing SMB host")
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) throw ServerException(ServerFailure.NOT_FOUND, "Invalid IPv6 host")
                val host = trimmed.substring(1, close)
                val rest = trimmed.substring(close + 1)
                if (rest.isEmpty()) return host to SMB_DEFAULT_PORT
                if (!rest.startsWith(':')) throw ServerException(ServerFailure.NOT_FOUND, "Invalid IPv6 host port")
                val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw ServerException(ServerFailure.NOT_FOUND, "Invalid SMB port")
                return host to port
            }
            if (trimmed.count { it == ':' } > 1) {
                // Bare IPv6 address without brackets (e.g. fd00::10)
                return trimmed to SMB_DEFAULT_PORT
            }
            val colon = trimmed.lastIndexOf(':')
            if (colon < 0) return trimmed to SMB_DEFAULT_PORT
            val host = trimmed.substring(0, colon)
            val port = trimmed.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw ServerException(ServerFailure.NOT_FOUND, "Invalid SMB port")
            return host to port
        }

        private fun percentDecode(input: String): String {
            if ('%' !in input) return input
            // Each UTF-16 code unit encodes to at most 3 UTF-8 bytes (4 bytes for a 2-unit surrogate pair).
            val bytes = ByteArray(input.length * 3)
            var byteCount = 0
            var i = 0
            while (i < input.length) {
                if (input[i] == '%' && i + 2 < input.length) {
                    val hi = input[i + 1].digitToIntOrNull(16)
                    val lo = input[i + 2].digitToIntOrNull(16)
                    if (hi != null && lo != null) {
                        bytes[byteCount++] = ((hi shl 4) or lo).toByte()
                        i += 3
                        continue
                    }
                }
                val runStart = i
                i++
                while (i < input.length && input[i] != '%') {
                    i++
                }
                val encoded = input.substring(runStart, i).encodeToByteArray()
                encoded.copyInto(bytes, byteCount)
                byteCount += encoded.size
            }
            return bytes.copyOf(byteCount).decodeToString()
        }
    }
}

internal data class SmbHostTarget(
    val host: String,
    val port: Int = SMB_DEFAULT_PORT,
    val embeddedDomain: String = "",
    val embeddedUsername: String = "",
    val embeddedPassword: String = "",
) {
    val baseAddress: String
        get() = buildString {
            append("smb://")
            if (':' in host) {
                append('[').append(host).append(']')
            } else {
                append(host)
            }
            if (port != SMB_DEFAULT_PORT) {
                append(':').append(port)
            }
        }
}

internal data class SmbParsedAddress(
    val location: SmbLocation,
    val embeddedUsername: String = "",
    val embeddedPassword: String = "",
    val embeddedDomain: String = "",
)

@Serializable
internal data class SmbFolderConfig(
    val path: String,
    val name: String,
    val kind: ServerMediaKind = ServerMediaKind.MIXED,
    val selected: Boolean = true,
    val browseOnly: Boolean = false,
)

@Serializable
internal data class SmbCredentials(
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val guest: Boolean = false,
    val customFolders: List<SmbFolderConfig> = emptyList(),
    val autoAddToSaved: Boolean = true,
) {
    val isGuest: Boolean
        get() = guest || (username.isBlank() && password.isBlank())

    val displayUserName: String
        get() = when {
            isGuest -> "Guest"
            domain.isNotBlank() -> "$domain\\$username"
            else -> username
        }

    val remoteUserId: String
        get() = when {
            isGuest -> "guest"
            domain.isNotBlank() -> "${domain.lowercase()}\\${username.lowercase()}"
            else -> username.lowercase()
        }

    override fun toString(): String = "SmbCredentials(user=${displayUserName}, guest=$isGuest, folders=${customFolders.size})"

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun decode(token: String): SmbCredentials = runCatching {
            json.decodeFromString(serializer(), token)
        }.getOrElse {
            throw ServerException(ServerFailure.AUTH_REQUIRED, "Invalid SMB credentials")
        }

        fun fromInputs(
            username: String,
            password: String,
            domain: String = "",
            guest: Boolean = false,
            customFolders: List<SmbFolderConfig> = emptyList(),
            autoAddToSaved: Boolean = true,
        ): SmbCredentials {
            val trimmedUser = username.trim()
            val trimmedDomain = domain.trim()
            val (parsedDomain, parsedUser) = if (trimmedDomain.isEmpty()) {
                splitDomainAndUser(trimmedUser)
            } else {
                trimmedDomain to trimmedUser
            }
            val effectiveGuest = guest || (parsedUser.isBlank() && password.isBlank())
            return SmbCredentials(
                username = if (effectiveGuest) "" else parsedUser,
                password = if (effectiveGuest) "" else password,
                domain = if (effectiveGuest) "" else parsedDomain,
                guest = effectiveGuest,
                customFolders = customFolders,
                autoAddToSaved = autoAddToSaved,
            )
        }
    }
}

internal fun splitDomainAndUser(rawUser: String): Pair<String, String> {
    val trimmed = rawUser.trim()
    val sep = trimmed.indexOfFirst { it == '\\' || it == ';' }
    return if (sep > 0) {
        trimmed.substring(0, sep).trim() to trimmed.substring(sep + 1).trim()
    } else {
        "" to trimmed
    }
}

internal fun normalizeSmbRelativePath(raw: String): String {
    val parts = raw.replace('\\', '/')
        .split('/')
        .map(String::trim)
        .filter { it.isNotEmpty() && it != "." }
    if (parts.any { it == ".." }) {
        throw ServerException(ServerFailure.FORBIDDEN, "Invalid SMB path traversal")
    }
    return parts.joinToString("/")
}

internal fun smbContentDedupKey(
    ids: SmbExternalIds,
    title: String,
    year: Int?,
): String = when {
    ids.tmdb != null -> "tmdb:${ids.tmdb}"
    ids.imdb != null -> "imdb:${ids.imdb.lowercase()}"
    ids.tvdb != null -> "tvdb:${ids.tvdb}"
    else -> "${SmbFilenameParser.normalizeTitleKey(title)}|${year ?: ""}"
}

internal fun smbSeriesDedupKey(
    ids: SmbExternalIds,
    title: String,
): String = when {
    ids.tmdb != null -> "tmdb:${ids.tmdb}"
    ids.tvdb != null -> "tvdb:${ids.tvdb}"
    ids.imdb != null -> "imdb:${ids.imdb.lowercase()}"
    else -> "title:${SmbFilenameParser.normalizeSeriesTitleKey(title)}"
}

internal fun smbSeriesCanMerge(
    aIds: SmbExternalIds,
    aTitle: String,
    aYear: Int?,
    aSeasons: Set<Int>,
    bIds: SmbExternalIds,
    bTitle: String,
    bYear: Int?,
    bSeasons: Set<Int>,
): Boolean {
    if (aIds.tmdb != null && bIds.tmdb != null && aIds.tmdb != bIds.tmdb) return false
    if (aIds.tvdb != null && bIds.tvdb != null && aIds.tvdb != bIds.tvdb) return false
    if (aIds.imdb != null && bIds.imdb != null && !aIds.imdb.equals(bIds.imdb, ignoreCase = true)) return false

    if ((aIds.tmdb != null && aIds.tmdb == bIds.tmdb) ||
        (aIds.tvdb != null && aIds.tvdb == bIds.tvdb) ||
        (aIds.imdb != null && aIds.imdb.equals(bIds.imdb, ignoreCase = true))
    ) {
        return true
    }

    val normA = SmbFilenameParser.normalizeSeriesTitleKey(aTitle)
    val normB = SmbFilenameParser.normalizeSeriesTitleKey(bTitle)
    if (normA.isEmpty() || normA != normB) return false
    if (aYear == null || bYear == null || aYear == bYear) return true
    // Same show title with disjoint seasons (e.g. Season 1 (2020) + Season 2 (2022)) belongs to the same series;
    // overlapping seasons with different years (e.g. The Office 2001 S01 vs 2005 S01) remain distinct.
    return aSeasons.isNotEmpty() && bSeasons.isNotEmpty() && aSeasons.intersect(bSeasons).isEmpty()
}

internal fun smbPathsOverlap(pathA: String, pathB: String): Boolean {
    val a = normalizeSmbRelativePath(pathA).lowercase()
    val b = normalizeSmbRelativePath(pathB).lowercase()
    return a == b || a.isEmpty() || b.isEmpty() || a.startsWith("$b/") || b.startsWith("$a/")
}

@Serializable
internal data class SmbExternalIds(
    val imdb: String? = null,
    val tmdb: Long? = null,
    val tvdb: Long? = null,
) {
    fun toTrackingExternalIds(): TrackingExternalIds = TrackingExternalIds(
        imdb = imdb?.takeIf { it.startsWith("tt") },
        tmdb = tmdb?.takeIf { it > 0L },
        tvdb = tvdb?.takeIf { it > 0L }?.toString(),
    )

    fun mergeMissing(other: SmbExternalIds): SmbExternalIds = SmbExternalIds(
        imdb = imdb ?: other.imdb,
        tmdb = tmdb ?: other.tmdb,
        tvdb = tvdb ?: other.tvdb,
    )

    val hasAny: Boolean
        get() = imdb != null || tmdb != null || tvdb != null
}

@Serializable
internal data class SmbPersonInfo(
    val name: String,
    val role: String? = null,
    val photo: String? = null,
)

@Serializable
internal data class SmbRichMetadata(
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val releaseDate: String? = null,
    val endYear: Int? = null,
    val status: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val ageRating: String? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val cast: List<SmbPersonInfo> = emptyList(),
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val tmdbEnriched: Boolean = false,
    val tmdbLastAttemptEpochMs: Long? = null,
)

@Serializable
internal data class SmbSubtitleFile(
    val relativePath: String,
    val fileName: String,
    val language: String,
    val label: String,
)

@Serializable
internal data class SmbMediaFile(
    val relativePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
    val container: String,
    val resolution: String? = null,
    val hdr: String? = null,
    val source: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val edition: String? = null,
    val subtitles: List<SmbSubtitleFile> = emptyList(),
)

@Serializable
internal data class SmbFileFingerprint(
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)

@Serializable
internal data class SmbIndexedMovie(
    val id: String,
    val libraryId: String,
    val parsedTitle: String,
    val parsedYear: Int? = null,
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val metadata: SmbRichMetadata = SmbRichMetadata(),
    val files: List<SmbMediaFile> = emptyList(),
    val localPosterPath: String? = null,
    val localBackdropPath: String? = null,
    val localLogoPath: String? = null,
) {
    val displayTitle: String
        get() = metadata.title?.takeIf { it.isNotBlank() } ?: parsedTitle

    val displayYear: Int?
        get() = metadata.year ?: parsedYear
}

@Serializable
internal data class SmbIndexedEpisode(
    val id: String,
    val seriesId: String,
    val season: Int,
    val episode: Int,
    val endEpisode: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val airDate: String? = null,
    val thumbnailUrl: String? = null,
    val runtimeMinutes: Int? = null,
    val rating: Double? = null,
    val files: List<SmbMediaFile> = emptyList(),
) {
    fun matchesEpisode(targetSeason: Int, targetEpisode: Int): Boolean {
        if (season != targetSeason) return false
        val end = endEpisode ?: episode
        return targetEpisode in episode..end
    }
}

@Serializable
internal data class SmbIndexedSeries(
    val id: String,
    val libraryId: String,
    val parsedTitle: String,
    val parsedYear: Int? = null,
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val metadata: SmbRichMetadata = SmbRichMetadata(),
    val episodes: List<SmbIndexedEpisode> = emptyList(),
    val enrichedSeasons: Set<Int> = emptySet(),
    val localPosterPath: String? = null,
    val localBackdropPath: String? = null,
    val localLogoPath: String? = null,
) {
    val displayTitle: String
        get() = metadata.title?.takeIf { it.isNotBlank() } ?: parsedTitle

    val displayYear: Int?
        get() = metadata.year ?: parsedYear
}

@Serializable
internal data class SmbIndexedLibrary(
    val libraryId: String,
    val name: String,
    val kind: ServerMediaKind,
    val movies: List<SmbIndexedMovie> = emptyList(),
    val series: List<SmbIndexedSeries> = emptyList(),
    val fileFingerprints: Map<String, SmbFileFingerprint> = emptyMap(),
    val nfoCache: Map<String, ParsedNfoMetadata> = emptyMap(),
    val indexedAtEpochMs: Long = 0L,
)

@Serializable
internal data class SmbConnectionIndex(
    val version: Int = SMB_INDEX_VERSION,
    val indexedAtEpochMs: Long = 0L,
    val libraries: Map<String, SmbIndexedLibrary> = emptyMap(),
    val negativeCacheEpoch: Int = 0,
) {
    fun summary(selectedLibraryIds: Set<String>? = null): SmbIndexSummary {
        val activeLibraries = if (selectedLibraryIds != null) {
            libraries.filterKeys { it in selectedLibraryIds }.values
        } else {
            libraries.values
        }
        val seenMovies = mutableSetOf<String>()
        val seenSeries = mutableSetOf<String>()
        val seenEpisodes = mutableSetOf<String>()
        val seenFiles = mutableSetOf<String>()
        activeLibraries.forEach { lib ->
            lib.movies.forEach { movie ->
                seenMovies += smbContentDedupKey(movie.externalIds, movie.displayTitle, movie.displayYear)
                if (movie.files.isEmpty()) {
                    seenFiles += "movie:${movie.id}"
                } else {
                    movie.files.forEach { file ->
                        seenFiles += normalizeSmbRelativePath(file.relativePath).lowercase()
                    }
                }
            }
            lib.series.forEach { show ->
                val showKey = smbSeriesDedupKey(show.externalIds, show.displayTitle)
                seenSeries += showKey
                show.episodes.forEach { ep ->
                    seenEpisodes += "$showKey|s${ep.season}e${ep.episode}"
                    if (ep.files.isEmpty()) {
                        seenFiles += "ep:${ep.id}"
                    } else {
                        ep.files.forEach { file ->
                            seenFiles += normalizeSmbRelativePath(file.relativePath).lowercase()
                        }
                    }
                }
            }
        }
        return SmbIndexSummary(
            movieCount = seenMovies.size,
            seriesCount = seenSeries.size,
            episodeCount = seenEpisodes.size,
            fileCount = seenFiles.size,
            indexedAtEpochMs = indexedAtEpochMs.takeIf { it > 0L },
        )
    }
}

@Serializable
data class SmbIndexSummary(
    val movieCount: Int = 0,
    val seriesCount: Int = 0,
    val episodeCount: Int = 0,
    val fileCount: Int = 0,
    val indexedAtEpochMs: Long? = null,
)

@Serializable
internal data class SmbIndexSummarySidecar(
    val version: Int = SMB_INDEX_VERSION,
    val indexedAtEpochMs: Long = 0L,
    val movieCount: Int = 0,
    val seriesCount: Int = 0,
    val episodeCount: Int = 0,
    val fileCount: Int = 0,
    val libraryIds: List<String> = emptyList(),
    val libraryItemCounts: Map<String, Int> = emptyMap(),
) {
    fun toSummary(): SmbIndexSummary = SmbIndexSummary(
        movieCount = movieCount,
        seriesCount = seriesCount,
        episodeCount = episodeCount,
        fileCount = fileCount,
        indexedAtEpochMs = indexedAtEpochMs.takeIf { it > 0L },
    )
}

internal const val SMB_BROWSE_CONTENT_TYPE = "smb_browse"

data class SmbBrowseItem(
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedEpochMs: Long = 0L,
    val parsedTitle: String = name,
    val resolution: String? = null,
    val hdr: String? = null,
    val container: String? = null,
)

enum class SmbIndexPhase {
    SCANNING,
    ENRICHING,
}

data class SmbIndexProgress(
    val connectionId: String,
    val phase: SmbIndexPhase,
    val scannedDirs: Int = 0,
    val foundVideos: Int = 0,
    val enrichedItems: Int = 0,
    val totalToEnrich: Int = 0,
)

internal data class SmbFileEntry(
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)

internal data class SmbConnectionCheck(
    val serverName: String,
)

internal data class SmbStreamHandle(
    val token: String,
    val url: String,
)
