package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.tmdb.buildTmdbUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs

internal data class SmbEnrichedResult(
    val externalIds: SmbExternalIds,
    val metadata: SmbRichMetadata,
)

internal data class SmbEpisodeMetadata(
    val title: String?,
    val overview: String?,
    val airDate: String?,
    val thumbnailUrl: String?,
    val runtimeMinutes: Int?,
    val rating: Double?,
)

internal class SmbMetadataEnricher(
    private val httpGet: suspend (String) -> String = { url -> httpGetText(url) },
    private val apiKeyProvider: () -> String = { TmdbSettingsRepository.effectiveApiKey() },
    private val languageProvider: () -> String = {
        TmdbSettingsRepository.snapshot().language.ifBlank { "en" }
    },
) {
    private val log = Logger.withTag("SmbMetadataEnricher")
    private val json = Json { ignoreUnknownKeys = true }
    private val semaphore = Semaphore(4)

    fun isConfigured(): Boolean = apiKeyProvider().trim().isNotEmpty()

    suspend fun enrichMovie(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
    ): SmbEnrichedResult? {
        val apiKey = apiKeyProvider().trim().ifEmpty { return null }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                val tmdbId = existingIds.tmdb
                    ?: existingIds.imdb?.let { findTmdbIdByImdb(it, isMovie = true, apiKey = apiKey) }
                    ?: searchMovieTmdbId(title, year, apiKey, language)
                    ?: return@withPermit null

                val details = fetch<TmdbMovieDetailWire>(
                    endpoint = "movie/$tmdbId",
                    apiKey = apiKey,
                    query = mapOf(
                        "language" to language,
                        "append_to_response" to "external_ids,credits,images",
                        "include_image_language" to "${language.substringBefore('-')},en,null",
                    ),
                ) ?: return@withPermit null

                val ids = existingIds.mergeMissing(
                    SmbExternalIds(
                        imdb = details.externalIds?.imdbId?.takeIf { it.startsWith("tt") }
                            ?: details.imdbId?.takeIf { it.startsWith("tt") },
                        tmdb = tmdbId,
                    ),
                )
                val releaseYear = details.releaseDate?.take(4)?.toIntOrNull()
                val directors = details.credits?.crew.orEmpty()
                    .filter { it.job.equals("Director", ignoreCase = true) }
                    .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    .distinct()
                val writers = details.credits?.crew.orEmpty()
                    .filter { it.department.equals("Writing", ignoreCase = true) }
                    .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    .distinct()
                    .take(5)
                val cast = details.credits?.cast.orEmpty()
                    .sortedBy { it.order ?: Int.MAX_VALUE }
                    .take(15)
                    .mapNotNull { actor ->
                        val name = actor.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        SmbPersonInfo(
                            name = name,
                            role = actor.character?.takeIf(String::isNotBlank),
                            photo = tmdbImage(actor.profilePath, "w185"),
                        )
                    }
                val logoPath = selectLogoPath(details.images?.logos.orEmpty(), language)

                SmbEnrichedResult(
                    externalIds = ids,
                    metadata = existingMetadata.copy(
                        title = details.title?.takeIf(String::isNotBlank) ?: existingMetadata.title,
                        originalTitle = details.originalTitle?.takeIf(String::isNotBlank) ?: existingMetadata.originalTitle,
                        year = releaseYear ?: existingMetadata.year,
                        releaseDate = details.releaseDate?.take(10)?.takeIf(String::isNotBlank) ?: existingMetadata.releaseDate,
                        status = details.status?.takeIf(String::isNotBlank) ?: existingMetadata.status,
                        overview = details.overview?.takeIf(String::isNotBlank) ?: existingMetadata.overview,
                        rating = details.voteAverage?.takeIf { it > 0.0 } ?: existingMetadata.rating,
                        runtimeMinutes = details.runtime?.takeIf { it > 0 } ?: existingMetadata.runtimeMinutes,
                        genres = details.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) }
                            .ifEmpty { existingMetadata.genres },
                        directors = directors.ifEmpty { existingMetadata.directors },
                        writers = writers.ifEmpty { existingMetadata.writers },
                        cast = cast.ifEmpty { existingMetadata.cast },
                        posterUrl = tmdbImage(details.posterPath, "w500") ?: existingMetadata.posterUrl,
                        backdropUrl = tmdbImage(details.backdropPath, "w1280") ?: existingMetadata.backdropUrl,
                        logoUrl = tmdbImage(logoPath, "w500") ?: existingMetadata.logoUrl,
                        tmdbEnriched = true,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log.w { "TMDB movie enrich failed for '$title': ${error.message}" }
                null
            }
        }
    }

    suspend fun enrichSeries(
        title: String,
        year: Int?,
        existingIds: SmbExternalIds,
        existingMetadata: SmbRichMetadata,
    ): SmbEnrichedResult? {
        val apiKey = apiKeyProvider().trim().ifEmpty { return null }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                val tmdbId = existingIds.tmdb
                    ?: existingIds.imdb?.let { findTmdbIdByImdb(it, isMovie = false, apiKey = apiKey) }
                    ?: existingIds.tvdb?.let { findTmdbIdByTvdb(it, apiKey = apiKey) }
                    ?: searchTvTmdbId(title, year, apiKey, language)
                    ?: return@withPermit null

                val details = fetch<TmdbTvDetailWire>(
                    endpoint = "tv/$tmdbId",
                    apiKey = apiKey,
                    query = mapOf(
                        "language" to language,
                        "append_to_response" to "external_ids,credits,images",
                        "include_image_language" to "${language.substringBefore('-')},en,null",
                    ),
                ) ?: return@withPermit null

                val ids = existingIds.mergeMissing(
                    SmbExternalIds(
                        imdb = details.externalIds?.imdbId?.takeIf { it.startsWith("tt") },
                        tmdb = tmdbId,
                        tvdb = details.externalIds?.tvdbId?.takeIf { it > 0L },
                    ),
                )
                val firstYear = details.firstAirDate?.take(4)?.toIntOrNull()
                val lastYear = details.lastAirDate?.take(4)?.toIntOrNull()
                val creators = details.createdBy.mapNotNull { it.name?.takeIf(String::isNotBlank) }.distinct()
                val cast = details.credits?.cast.orEmpty()
                    .sortedBy { it.order ?: Int.MAX_VALUE }
                    .take(15)
                    .mapNotNull { actor ->
                        val name = actor.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        SmbPersonInfo(
                            name = name,
                            role = actor.character?.takeIf(String::isNotBlank),
                            photo = tmdbImage(actor.profilePath, "w185"),
                        )
                    }
                val logoPath = selectLogoPath(details.images?.logos.orEmpty(), language)

                SmbEnrichedResult(
                    externalIds = ids,
                    metadata = existingMetadata.copy(
                        title = details.name?.takeIf(String::isNotBlank) ?: existingMetadata.title,
                        originalTitle = details.originalName?.takeIf(String::isNotBlank) ?: existingMetadata.originalTitle,
                        year = firstYear ?: existingMetadata.year,
                        releaseDate = details.firstAirDate?.take(10)?.takeIf(String::isNotBlank) ?: existingMetadata.releaseDate,
                        endYear = lastYear ?: existingMetadata.endYear,
                        status = details.status?.takeIf(String::isNotBlank) ?: existingMetadata.status,
                        overview = details.overview?.takeIf(String::isNotBlank) ?: existingMetadata.overview,
                        rating = details.voteAverage?.takeIf { it > 0.0 } ?: existingMetadata.rating,
                        runtimeMinutes = details.episodeRunTime.firstOrNull { it > 0 } ?: existingMetadata.runtimeMinutes,
                        genres = details.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) }
                            .ifEmpty { existingMetadata.genres },
                        directors = creators.ifEmpty { existingMetadata.directors },
                        cast = cast.ifEmpty { existingMetadata.cast },
                        posterUrl = tmdbImage(details.posterPath, "w500") ?: existingMetadata.posterUrl,
                        backdropUrl = tmdbImage(details.backdropPath, "w1280") ?: existingMetadata.backdropUrl,
                        logoUrl = tmdbImage(logoPath, "w500") ?: existingMetadata.logoUrl,
                        tmdbEnriched = true,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log.w { "TMDB series enrich failed for '$title': ${error.message}" }
                null
            }
        }
    }

    suspend fun fetchSeasonEpisodes(tmdbId: Long, seasonNumber: Int): Map<Int, SmbEpisodeMetadata> {
        val apiKey = apiKeyProvider().trim().ifEmpty { return emptyMap() }
        val language = languageProvider().trim().ifEmpty { "en" }
        return semaphore.withPermit {
            try {
                val season = fetch<TmdbSeasonDetailWire>(
                    endpoint = "tv/$tmdbId/season/$seasonNumber",
                    apiKey = apiKey,
                    query = mapOf("language" to language),
                ) ?: return@withPermit emptyMap()

                season.episodes.mapNotNull { ep ->
                    val number = ep.episodeNumber ?: return@mapNotNull null
                    number to SmbEpisodeMetadata(
                        title = ep.name?.takeIf(String::isNotBlank),
                        overview = ep.overview?.takeIf(String::isNotBlank),
                        airDate = ep.airDate?.take(10)?.takeIf(String::isNotBlank),
                        thumbnailUrl = tmdbImage(ep.stillPath, "w500"),
                        runtimeMinutes = ep.runtime?.takeIf { it > 0 },
                        rating = ep.voteAverage?.takeIf { it > 0.0 },
                    )
                }.toMap()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log.w { "TMDB season $seasonNumber fetch failed for tv/$tmdbId: ${error.message}" }
                emptyMap()
            }
        }
    }

    private suspend fun findTmdbIdByImdb(imdbId: String, isMovie: Boolean, apiKey: String): Long? {
        val response = fetch<TmdbFindWire>(
            endpoint = "find/$imdbId",
            apiKey = apiKey,
            query = mapOf("external_source" to "imdb_id"),
        ) ?: return null
        return (if (isMovie) response.movieResults else response.tvResults)
            .firstOrNull()?.id?.takeIf { it > 0L }
    }

    private suspend fun findTmdbIdByTvdb(tvdbId: Long, apiKey: String): Long? {
        val response = fetch<TmdbFindWire>(
            endpoint = "find/$tvdbId",
            apiKey = apiKey,
            query = mapOf("external_source" to "tvdb_id"),
        ) ?: return null
        return response.tvResults.firstOrNull()?.id?.takeIf { it > 0L }
    }

    private suspend fun searchMovieTmdbId(
        title: String,
        year: Int?,
        apiKey: String,
        language: String,
    ): Long? {
        val encodedQuery = urlEncodeQueryValue(title)
        val firstPass = fetch<TmdbSearchMovieResponseWire>(
            endpoint = "search/movie",
            apiKey = apiKey,
            query = buildMap {
                put("query", encodedQuery)
                put("language", language)
                if (year != null) put("year", year.toString())
            },
        )?.results.orEmpty()

        val candidates = if (firstPass.isEmpty() && year != null) {
            fetch<TmdbSearchMovieResponseWire>(
                endpoint = "search/movie",
                apiKey = apiKey,
                query = mapOf("query" to encodedQuery, "language" to language),
            )?.results.orEmpty()
        } else {
            firstPass
        }

        return pickBestSearchMatch(
            targetTitle = title,
            targetYear = year,
            candidates = candidates.map {
                SearchCandidate(
                    id = it.id,
                    title = it.title.orEmpty(),
                    originalTitle = it.originalTitle.orEmpty(),
                    year = it.releaseDate?.take(4)?.toIntOrNull(),
                    popularity = it.popularity ?: 0.0,
                )
            },
        )
    }

    private suspend fun searchTvTmdbId(
        title: String,
        year: Int?,
        apiKey: String,
        language: String,
    ): Long? {
        val encodedQuery = urlEncodeQueryValue(title)
        val firstPass = fetch<TmdbSearchTvResponseWire>(
            endpoint = "search/tv",
            apiKey = apiKey,
            query = buildMap {
                put("query", encodedQuery)
                put("language", language)
                if (year != null) put("first_air_date_year", year.toString())
            },
        )?.results.orEmpty()

        val candidates = if (firstPass.isEmpty() && year != null) {
            fetch<TmdbSearchTvResponseWire>(
                endpoint = "search/tv",
                apiKey = apiKey,
                query = mapOf("query" to encodedQuery, "language" to language),
            )?.results.orEmpty()
        } else {
            firstPass
        }

        return pickBestSearchMatch(
            targetTitle = title,
            targetYear = year,
            candidates = candidates.map {
                SearchCandidate(
                    id = it.id,
                    title = it.name.orEmpty(),
                    originalTitle = it.originalName.orEmpty(),
                    year = it.firstAirDate?.take(4)?.toIntOrNull(),
                    popularity = it.popularity ?: 0.0,
                )
            },
        )
    }

    private suspend inline fun <reified T> fetch(
        endpoint: String,
        apiKey: String,
        query: Map<String, String> = emptyMap(),
    ): T? {
        val url = buildTmdbUrl(endpoint = endpoint, apiKey = apiKey, query = query)
        val body = httpGet(url)
        return runCatching { json.decodeFromString<T>(body) }.getOrNull()
    }

    private fun selectLogoPath(logos: List<TmdbImageWire>, language: String): String? {
        val preferredLang = language.substringBefore('-').lowercase()
        return logos
            .filter { !it.filePath.isNullOrBlank() && !it.filePath.endsWith(".svg", ignoreCase = true) }
            .sortedWith(
                compareBy<TmdbImageWire>(
                    {
                        when (it.iso6391?.lowercase()) {
                            preferredLang -> 0
                            "en" -> 1
                            null, "" -> 2
                            else -> 3
                        }
                    },
                    { -(it.voteAverage ?: 0.0) },
                ),
            )
            .firstOrNull()?.filePath
    }

    private fun tmdbImage(path: String?, size: String): String? =
        path?.trim()?.takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/$size$it" }
}

internal data class SearchCandidate(
    val id: Long,
    val title: String,
    val originalTitle: String,
    val year: Int?,
    val popularity: Double,
)

internal fun pickBestSearchMatch(
    targetTitle: String,
    targetYear: Int?,
    candidates: List<SearchCandidate>,
): Long? {
    if (candidates.isEmpty()) return null
    val normalizedTarget = SmbFilenameParser.normalizeTitleKey(targetTitle)
    if (normalizedTarget.isEmpty()) return null

    val scored = candidates
        .filter { it.id > 0L }
        .map { candidate ->
            val candidateTitles = listOf(candidate.title, candidate.originalTitle)
                .map(SmbFilenameParser::normalizeTitleKey)
                .filter { it.isNotEmpty() }
            val titleScore = candidateTitles.maxOfOrNull { norm ->
                when {
                    norm == normalizedTarget -> 100.0
                    norm.startsWith(normalizedTarget) || normalizedTarget.startsWith(norm) -> 60.0
                    norm.contains(normalizedTarget) || normalizedTarget.contains(norm) -> 35.0
                    else -> 0.0
                }
            } ?: 0.0

            var score = titleScore
            if (targetYear != null && candidate.year != null) {
                val diff = abs(targetYear - candidate.year)
                score += when {
                    diff == 0 -> 50.0
                    diff == 1 -> 25.0
                    diff <= 2 -> 5.0
                    else -> -40.0
                }
            }
            score += candidate.popularity.coerceAtMost(500.0) / 50.0
            Triple(candidate.id, titleScore, score)
        }
        .filter { (_, titleScore, totalScore) -> titleScore > 0.0 && totalScore >= 30.0 }

    return scored.maxByOrNull { it.third }?.first
}

internal fun urlEncodeQueryValue(value: String): String = buildString(value.length * 2) {
    for (byte in value.encodeToByteArray()) {
        val unsigned = byte.toInt() and 0xFF
        val ch = unsigned.toChar()
        if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
            append(ch)
        } else if (ch == ' ') {
            append("%20")
        } else {
            append('%')
            append("0123456789ABCDEF"[unsigned ushr 4])
            append("0123456789ABCDEF"[unsigned and 0x0F])
        }
    }
}

@Serializable
private data class TmdbFindWire(
    @SerialName("movie_results") val movieResults: List<TmdbIdOnlyWire> = emptyList(),
    @SerialName("tv_results") val tvResults: List<TmdbIdOnlyWire> = emptyList(),
)

@Serializable
private data class TmdbIdOnlyWire(val id: Long = 0L)

@Serializable
private data class TmdbSearchMovieResponseWire(
    val results: List<TmdbSearchMovieWire> = emptyList(),
)

@Serializable
private data class TmdbSearchMovieWire(
    val id: Long = 0L,
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val popularity: Double? = null,
)

@Serializable
private data class TmdbSearchTvResponseWire(
    val results: List<TmdbSearchTvWire> = emptyList(),
)

@Serializable
private data class TmdbSearchTvWire(
    val id: Long = 0L,
    val name: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    val popularity: Double? = null,
)

@Serializable
private data class TmdbMovieDetailWire(
    val id: Long = 0L,
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val overview: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val runtime: Int? = null,
    val status: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    val genres: List<TmdbGenreWire> = emptyList(),
    @SerialName("external_ids") val externalIds: TmdbExternalIdsWire? = null,
    val credits: TmdbCreditsWire? = null,
    val images: TmdbImagesWire? = null,
)

@Serializable
private data class TmdbTvDetailWire(
    val id: Long = 0L,
    val name: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    val overview: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("last_air_date") val lastAirDate: String? = null,
    val status: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("episode_run_time") val episodeRunTime: List<Int> = emptyList(),
    val genres: List<TmdbGenreWire> = emptyList(),
    @SerialName("created_by") val createdBy: List<TmdbCreatorWire> = emptyList(),
    @SerialName("external_ids") val externalIds: TmdbExternalIdsWire? = null,
    val credits: TmdbCreditsWire? = null,
    val images: TmdbImagesWire? = null,
)

@Serializable
private data class TmdbGenreWire(val name: String? = null)

@Serializable
private data class TmdbCreatorWire(val name: String? = null)

@Serializable
private data class TmdbExternalIdsWire(
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("tvdb_id") val tvdbId: Long? = null,
)

@Serializable
private data class TmdbCreditsWire(
    val cast: List<TmdbCastWire> = emptyList(),
    val crew: List<TmdbCrewWire> = emptyList(),
)

@Serializable
private data class TmdbCastWire(
    val name: String? = null,
    val character: String? = null,
    @SerialName("profile_path") val profilePath: String? = null,
    val order: Int? = null,
)

@Serializable
private data class TmdbCrewWire(
    val name: String? = null,
    val job: String? = null,
    val department: String? = null,
)

@Serializable
private data class TmdbImagesWire(
    val logos: List<TmdbImageWire> = emptyList(),
)

@Serializable
private data class TmdbImageWire(
    @SerialName("file_path") val filePath: String? = null,
    @SerialName("iso_639_1") val iso6391: String? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
)

@Serializable
private data class TmdbSeasonDetailWire(
    val episodes: List<TmdbEpisodeWire> = emptyList(),
)

@Serializable
private data class TmdbEpisodeWire(
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("still_path") val stillPath: String? = null,
    val runtime: Int? = null,
    @SerialName("vote_average") val voteAverage: Double? = null,
)
