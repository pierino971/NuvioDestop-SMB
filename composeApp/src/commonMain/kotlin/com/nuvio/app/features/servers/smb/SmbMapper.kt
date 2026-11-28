package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaPerson
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.PosterShape
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerItemDetails
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPlaybackTarget
import com.nuvio.app.features.servers.ServerTitle
import kotlin.math.roundToInt

internal class SmbMapper(
    private val connectionId: String,
    private val resolveLocalArtUrl: (String?) -> String? = { null },
) {
    fun ref(itemId: String): String = ServerItemRef(connectionId, itemId).encode()

    fun movieTitle(movie: SmbIndexedMovie): ServerTitle = ServerTitle(
        preview = MetaPreview(
            id = ref(movie.id),
            type = ServerMediaKind.MOVIE.contentType,
            name = movie.displayTitle,
            poster = movie.metadata.posterUrl ?: resolveLocalArtUrl(movie.localPosterPath),
            banner = movie.metadata.backdropUrl ?: resolveLocalArtUrl(movie.localBackdropPath),
            logo = movie.metadata.logoUrl ?: resolveLocalArtUrl(movie.localLogoPath),
            posterShape = PosterShape.Poster,
            description = movie.metadata.overview,
            releaseInfo = movie.displayYear?.toString(),
            rawReleaseDate = movie.metadata.releaseDate,
            imdbRating = movie.metadata.rating?.formatRating(),
            genres = movie.metadata.genres,
        ),
        externalIds = movie.externalIds.toTrackingExternalIds(),
    )

    fun seriesTitle(series: SmbIndexedSeries): ServerTitle = ServerTitle(
        preview = MetaPreview(
            id = ref(series.id),
            type = ServerMediaKind.SERIES.contentType,
            name = series.displayTitle,
            poster = series.metadata.posterUrl ?: resolveLocalArtUrl(series.localPosterPath),
            banner = series.metadata.backdropUrl ?: resolveLocalArtUrl(series.localBackdropPath),
            logo = series.metadata.logoUrl ?: resolveLocalArtUrl(series.localLogoPath),
            posterShape = PosterShape.Poster,
            description = series.metadata.overview,
            releaseInfo = series.releaseInfo(),
            rawReleaseDate = series.metadata.releaseDate,
            imdbRating = series.metadata.rating?.formatRating(),
            genres = series.metadata.genres,
        ),
        externalIds = series.externalIds.toTrackingExternalIds(),
    )

    fun movieLibraryItem(movie: SmbIndexedMovie, savedAtEpochMs: Long): LibraryItem {
        val trackingIds = movie.externalIds.toTrackingExternalIds()
        return LibraryItem(
            id = ref(movie.id),
            type = ServerMediaKind.MOVIE.contentType,
            name = movie.displayTitle,
            poster = movie.metadata.posterUrl ?: resolveLocalArtUrl(movie.localPosterPath),
            banner = movie.metadata.backdropUrl ?: resolveLocalArtUrl(movie.localBackdropPath),
            logo = movie.metadata.logoUrl ?: resolveLocalArtUrl(movie.localLogoPath),
            description = movie.metadata.overview,
            releaseInfo = movie.displayYear?.toString(),
            imdbRating = movie.metadata.rating?.formatRating(),
            genres = movie.metadata.genres,
            posterShape = PosterShape.Poster,
            imdbId = trackingIds.imdb,
            tmdbId = trackingIds.tmdb?.takeIf { it in 1L..Int.MAX_VALUE }?.toInt(),
            savedAtEpochMs = savedAtEpochMs,
        )
    }

    fun seriesLibraryItem(series: SmbIndexedSeries, savedAtEpochMs: Long): LibraryItem {
        val trackingIds = series.externalIds.toTrackingExternalIds()
        return LibraryItem(
            id = ref(series.id),
            type = ServerMediaKind.SERIES.contentType,
            name = series.displayTitle,
            poster = series.metadata.posterUrl ?: resolveLocalArtUrl(series.localPosterPath),
            banner = series.metadata.backdropUrl ?: resolveLocalArtUrl(series.localBackdropPath),
            logo = series.metadata.logoUrl ?: resolveLocalArtUrl(series.localLogoPath),
            description = series.metadata.overview,
            releaseInfo = series.releaseInfo(),
            imdbRating = series.metadata.rating?.formatRating(),
            genres = series.metadata.genres,
            posterShape = PosterShape.Poster,
            imdbId = trackingIds.imdb,
            tmdbId = trackingIds.tmdb?.takeIf { it in 1L..Int.MAX_VALUE }?.toInt(),
            savedAtEpochMs = savedAtEpochMs,
        )
    }

    fun movieDetails(movie: SmbIndexedMovie): ServerItemDetails {
        val externalIds = movie.externalIds.toTrackingExternalIds()
        return ServerItemDetails(
            meta = MetaDetails(
                id = ref(movie.id),
                type = ServerMediaKind.MOVIE.contentType,
                name = movie.displayTitle,
                imdbId = externalIds.imdb,
                poster = movie.metadata.posterUrl ?: resolveLocalArtUrl(movie.localPosterPath),
                background = movie.metadata.backdropUrl ?: resolveLocalArtUrl(movie.localBackdropPath),
                logo = movie.metadata.logoUrl ?: resolveLocalArtUrl(movie.localLogoPath),
                description = movie.metadata.overview,
                releaseInfo = movie.displayYear?.toString(),
                status = movie.metadata.status,
                imdbRating = movie.metadata.rating?.formatRating(),
                ageRating = movie.metadata.ageRating,
                runtime = movie.metadata.runtimeMinutes?.let { "$it min" },
                genres = movie.metadata.genres,
                director = movie.metadata.directors,
                writer = movie.metadata.writers,
                cast = movie.metadata.cast.map { person ->
                    MetaPerson(name = person.name, role = person.role, photo = person.photo)
                },
            ),
            externalIds = externalIds,
        )
    }

    fun seriesDetails(series: SmbIndexedSeries): ServerItemDetails {
        val externalIds = series.externalIds.toTrackingExternalIds()
        return ServerItemDetails(
            meta = MetaDetails(
                id = ref(series.id),
                type = ServerMediaKind.SERIES.contentType,
                name = series.displayTitle,
                imdbId = externalIds.imdb,
                poster = series.metadata.posterUrl ?: resolveLocalArtUrl(series.localPosterPath),
                background = series.metadata.backdropUrl ?: resolveLocalArtUrl(series.localBackdropPath),
                logo = series.metadata.logoUrl ?: resolveLocalArtUrl(series.localLogoPath),
                description = series.metadata.overview,
                releaseInfo = series.releaseInfo(),
                status = series.metadata.status,
                imdbRating = series.metadata.rating?.formatRating(),
                ageRating = series.metadata.ageRating,
                runtime = series.metadata.runtimeMinutes?.let { "$it min" },
                genres = series.metadata.genres,
                director = series.metadata.directors,
                writer = series.metadata.writers,
                cast = series.metadata.cast.map { person ->
                    MetaPerson(name = person.name, role = person.role, photo = person.photo)
                },
                videos = series.episodes.map(::episodeVideo),
            ),
            externalIds = externalIds,
        )
    }

    fun episodeVideo(episode: SmbIndexedEpisode): MetaVideo {
        val defaultTitle = if (episode.endEpisode != null && episode.endEpisode > episode.episode) {
            "Episodes ${episode.episode}-${episode.endEpisode}"
        } else {
            "Episode ${episode.episode}"
        }
        return MetaVideo(
            id = ref(episode.id),
            title = episode.title?.takeIf { it.isNotBlank() } ?: defaultTitle,
            released = episode.airDate,
            available = episode.files.isNotEmpty(),
            thumbnail = episode.thumbnailUrl,
            season = episode.season,
            episode = episode.episode,
            overview = episode.overview,
            runtime = episode.runtimeMinutes,
            rating = episode.rating,
        )
    }

    fun candidates(itemId: String, files: List<SmbMediaFile>): List<ServerCandidate> {
        val itemRef = ServerItemRef(connectionId, itemId)
        return files.map { file ->
            val primaryParts = listOfNotNull(
                file.resolution,
                file.hdr,
                file.edition,
                file.source,
            )
            val title = primaryParts.joinToString(" · ").ifBlank {
                file.container.ifBlank { file.fileName }
            }
            val detailParts = listOfNotNull(
                file.videoCodec,
                file.audioCodec,
                file.container.takeIf { it.isNotBlank() },
                file.subtitles.size.takeIf { it > 0 }?.let { count ->
                    if (count == 1) "1 subtitle" else "$count subtitles"
                },
            )
            ServerCandidate(
                target = ServerPlaybackTarget(item = itemRef, mediaSourceId = file.relativePath),
                title = title,
                description = detailParts.joinToString(" • ").ifBlank { null },
                filename = file.fileName,
                sizeBytes = file.sizeBytes.takeIf { it > 0L },
            )
        }
    }

    private fun SmbIndexedSeries.releaseInfo(): String? {
        val start = displayYear ?: return null
        val end = metadata.endYear
        return when {
            metadata.status.equals("Returning Series", ignoreCase = true) ||
                metadata.status.equals("Continuing", ignoreCase = true) -> "$start–"
            end != null && end > start -> "$start–$end"
            else -> start.toString()
        }
    }

    private fun Double.formatRating(): String = ((this * 10.0).roundToInt() / 10.0).toString()
}
