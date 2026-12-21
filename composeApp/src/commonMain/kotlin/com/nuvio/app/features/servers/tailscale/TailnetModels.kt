package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.servers.ServerMediaKind
import kotlinx.serialization.Serializable

internal const val TAILNET_PEER_PROVIDER_ID = "tailnet_smb"
internal const val TAILNET_SERVICE_PORT = 7842

@Serializable
internal data class TailnetExternalIdsDto(
    val imdb: String? = null,
    val tmdb: Long? = null,
    val tvdb: String? = null,
)

@Serializable
internal data class TailnetManifestDto(
    val nodeId: String = "",
    val hostname: String = "",
    val catalogVersion: Long = 0L,
    val connections: List<TailnetHostedConnectionDto> = emptyList(),
)

@Serializable
internal data class TailnetHostedConnectionDto(
    val connectionId: String,
    val name: String,
    val libraries: List<TailnetHostedLibraryDto> = emptyList(),
)

@Serializable
internal data class TailnetHostedLibraryDto(
    val id: String,
    val name: String,
    val kind: ServerMediaKind = ServerMediaKind.MIXED,
    val selected: Boolean = true,
    val itemCount: Int = 0,
)

@Serializable
internal data class TailnetHostedTitleDto(
    val connectionId: String,
    val libraryId: String,
    val itemId: String,
    val mediaType: String,
    val name: String,
    val posterUrl: String? = null,
    val localPosterPath: String? = null,
    val backdropUrl: String? = null,
    val localBackdropPath: String? = null,
    val logoUrl: String? = null,
    val localLogoPath: String? = null,
    val overview: String? = null,
    val year: Int? = null,
    val imdbRating: Double? = null,
    val genres: List<String> = emptyList(),
    val runtime: Int? = null,
    val externalIds: TailnetExternalIdsDto = TailnetExternalIdsDto(),
)

@Serializable
internal data class TailnetLibraryPageDto(
    val catalogVersion: Long = 0L,
    val totalCount: Int = 0,
    val items: List<TailnetHostedTitleDto> = emptyList(),
)

@Serializable
internal data class TailnetSubtitleDto(
    val path: String,
    val language: String,
    val title: String? = null,
)

@Serializable
internal data class TailnetHostedEpisodeDto(
    val id: String,
    val season: Int = 0,
    val episode: Int = 0,
    val name: String = "",
    val overview: String? = null,
    val stillUrl: String? = null,
    val runtimeMinutes: Int? = null,
    val released: String? = null,
    val mediaSourceId: String = "",
    val fileName: String = "",
    val sizeBytes: Long = 0L,
    val subtitles: List<TailnetSubtitleDto> = emptyList(),
)

@Serializable
internal data class TailnetItemDetailsDto(
    val item: TailnetHostedTitleDto,
    val episodes: List<TailnetHostedEpisodeDto> = emptyList(),
    val files: List<TailnetHostedEpisodeDto> = emptyList(),
    val castNames: List<String> = emptyList(),
    val directorNames: List<String> = emptyList(),
    val status: String? = null,
    val parsedTitle: String? = null,
    val parsedYear: Int? = null,
    val tmdbEnriched: Boolean? = null,
    val libraryName: String? = null,
    val libraryKind: ServerMediaKind? = null,
)

@Serializable
internal data class TailnetPeerTokenDto(
    val peerHost: String,
    val servicePort: Int = TAILNET_SERVICE_PORT,
    val hostname: String = "",
    val nodeId: String = "",
    val catalogVersion: Long = 0L,
)
