package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.time.Clock

internal class SmbIndexer(
    private val transport: SmbTransport,
    private val enricher: SmbMetadataEnricher,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val log = Logger.withTag("SmbIndexer")

    suspend fun indexLibrary(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        library: ServerLibrary,
        previous: SmbIndexedLibrary?,
        forceRefresh: Boolean = false,
        onProgress: (SmbIndexProgress) -> Unit = {},
        onScanComplete: suspend (SmbIndexedLibrary) -> Unit = {},
    ): SmbIndexedLibrary {
        val libraryRoot = normalizeSmbRelativePath(library.id)
        val scannedVideos = mutableListOf<ScannedVideo>()
        val directoryNfoCache = mutableMapOf<String, ParsedNfoMetadata?>()
        val directoryArtCache = mutableMapOf<String, LocalArt>()
        val auxiliaryFingerprints = linkedMapOf<String, SmbFileFingerprint>()
        val visitedDirs = mutableSetOf<String>()
        val seenVideoPaths = mutableSetOf<String>()
        var scannedDirs = 0

        suspend fun readNfo(relativePath: String): ParsedNfoMetadata? =
            runCatching { transport.readTextFile(location, credentials, relativePath)?.let(SmbNfoParser::parse) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()

        suspend fun walk(relativeDir: String, depth: Int) {
            if (depth > MAX_SCAN_DEPTH) return
            val dirKey = relativeDir.lowercase()
            if (!visitedDirs.add(dirKey)) return

            val entries = try {
                transport.listDirectory(location, credentials, relativeDir)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Propagate failures on the library root itself so connectivity/auth errors surface clearly.
                if (depth == 0) throw error
                log.w { "Skipping unreadable SMB directory '$relativeDir': ${error.message}" }
                return
            }

            scannedDirs++
            val dirs = entries.filter { it.isDirectory }
            val files = entries.filterNot { it.isDirectory }

            val videos = files.filter { SmbFilenameParser.isVideoFile(it.name) && !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes) }
            val siblingSubs = files.filter { SmbFilenameParser.isSubtitleFile(it.name) }
            val nfoFiles = files.filter { it.name.endsWith(".nfo", ignoreCase = true) }
            val imageFiles = files.filter { it.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }

            // Track sidecar/NFO/artwork fingerprints so adding subtitles, NFOs, or posters triggers incremental re-index.
            siblingSubs.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
            nfoFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
            imageFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }

            // Collect directory-generic local artwork (poster.jpg, fanart.jpg, clearlogo.png)
            directoryArtCache[relativeDir] = detectDirectoryLocalArt(imageFiles)

            // Collect directory-level NFO (tvshow.nfo or movie.nfo)
            val showNfoEntry = nfoFiles.firstOrNull { it.name.equals("tvshow.nfo", ignoreCase = true) }
            if (showNfoEntry != null) {
                directoryNfoCache["show:$relativeDir"] = readNfo(showNfoEntry.relativePath)
            }
            val movieNfoEntry = nfoFiles.firstOrNull { it.name.equals("movie.nfo", ignoreCase = true) }
            if (movieNfoEntry != null) {
                directoryNfoCache["movie:$relativeDir"] = readNfo(movieNfoEntry.relativePath)
            }

            // Collect sidecar subtitles from Subs/ or Subtitles/ subdirectories
            val subDirSubtitles = mutableListOf<SmbFileEntry>()
            if (videos.isNotEmpty()) {
                dirs.filter { it.name.trim().lowercase() in SmbFilenameParser.SUBTITLE_DIR_NAMES }.forEach { subDir ->
                    runCatching { transport.listDirectory(location, credentials, subDir.relativePath) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                        .orEmpty()
                        .filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
                        .forEach { sub ->
                            subDirSubtitles += sub
                            auxiliaryFingerprints[sub.relativePath] = SmbFileFingerprint(sub.sizeBytes, sub.lastModifiedEpochMs)
                        }
                }
            }

            for (video in videos) {
                val videoPathKey = normalizeSmbRelativePath(video.relativePath).lowercase()
                if (!seenVideoPaths.add(videoPathKey)) continue
                val stem = video.name.substringBeforeLast('.')
                val matchingNfo = nfoFiles.firstOrNull {
                    it.name.substringBeforeLast('.').equals(stem, ignoreCase = true)
                }?.let { readNfo(it.relativePath) }

                val subtitles = SmbFilenameParser.matchSidecarSubtitles(
                    videoFileName = video.name,
                    siblingSubtitles = siblingSubs,
                    subDirSubtitles = subDirSubtitles,
                    singleVideoInDir = videos.size == 1,
                )

                val fileArt = detectFileLocalArt(stem, imageFiles)

                scannedVideos += ScannedVideo(
                    entry = video,
                    dirPath = relativeDir,
                    relativeToLibrary = relativeToRoot(video.relativePath, libraryRoot),
                    subtitles = subtitles,
                    fileNfo = matchingNfo,
                    fileArt = fileArt,
                )
            }

            onProgress(
                SmbIndexProgress(
                    connectionId = connectionId,
                    phase = SmbIndexPhase.SCANNING,
                    scannedDirs = scannedDirs,
                    foundVideos = scannedVideos.size,
                ),
            )

            for (dir in dirs) {
                if (!SmbFilenameParser.isIgnoredDirectory(dir.name)) {
                    walk(dir.relativePath, depth + 1)
                }
            }
        }

        walk(libraryRoot, depth = 0)

        val currentFingerprints = linkedMapOf<String, SmbFileFingerprint>().apply {
            scannedVideos.forEach {
                put(it.entry.relativePath, SmbFileFingerprint(it.entry.sizeBytes, it.entry.lastModifiedEpochMs))
            }
            putAll(auxiliaryFingerprints)
        }

        // Fast path: if fingerprints are identical and previous index already has TMDB enrichment (or TMDB isn't configured), reuse!
        if (!forceRefresh &&
            previous != null &&
            previous.kind == library.kind &&
            previous.fileFingerprints == currentFingerprints &&
            (!enricher.isConfigured() || allEnriched(previous))
        ) {
            return previous.copy(name = library.name, indexedAtEpochMs = nowMs())
        }

        // Index previous movies and series by ID and by normalized key for incremental reuse
        val previousMoviesById = previous?.movies.orEmpty().associateBy { it.id }
        val previousSeriesById = previous?.series.orEmpty().associateBy { it.id }

        val parsedVideos = scannedVideos.map { video ->
            video to SmbFilenameParser.parseMediaFile(video.relativeToLibrary, library.kind)
        }
        // A directory is a dedicated single-movie folder if all movie videos in it belong to the same movie title
        // (e.g., 1 video or multi-version copies of the same film). Flat multi-movie folders must NOT share movie.nfo or folder.jpg.
        val dedicatedMovieDirs = parsedVideos
            .filter { (_, parsed) -> !(parsed.isEpisode && parsed.season != null && parsed.episode != null) }
            .groupBy { (video, _) -> video.dirPath }
            .filterValues { entries ->
                entries.map { (_, p) -> SmbFilenameParser.normalizeTitleKey(p.title) }.distinct().size == 1
            }
            .keys

        val movieBuckets = linkedMapOf<String, MovieAccumulator>()
        val seriesBuckets = linkedMapOf<String, SeriesAccumulator>()

        for ((video, parsed) in parsedVideos) {
            val parentDir = video.dirPath
            val grandParentDir = parentDir.substringBeforeLast('/', "")
            val mediaFile = SmbMediaFile(
                relativePath = video.entry.relativePath,
                fileName = video.entry.name,
                sizeBytes = video.entry.sizeBytes,
                lastModifiedEpochMs = video.entry.lastModifiedEpochMs,
                container = parsed.quality.container,
                resolution = parsed.quality.resolution,
                hdr = parsed.quality.hdr,
                source = parsed.quality.source,
                videoCodec = parsed.quality.videoCodec,
                audioCodec = parsed.quality.audioCodec,
                edition = parsed.quality.edition,
                subtitles = video.subtitles,
            )

            if (parsed.isEpisode && parsed.season != null && parsed.episode != null) {
                val showDir = if (SmbFilenameParser.parseSeasonFolderNumber(parentDir.substringAfterLast('/')) != null) {
                    grandParentDir
                } else {
                    parentDir
                }
                val showNfo = directoryNfoCache["show:$showDir"] ?: directoryNfoCache["show:$parentDir"]
                val effectiveTitle = showNfo?.title
                    ?.let(SmbFilenameParser::stripSeasonMarkersFromShowTitle)
                    ?.ifBlank { null }
                    ?: SmbFilenameParser.stripSeasonMarkersFromShowTitle(parsed.title)
                val effectiveYear = showNfo?.year ?: parsed.year
                val effectiveIds = (showNfo?.externalIds ?: SmbExternalIds()).mergeMissing(parsed.externalIds)
                val seriesKey = buildSeriesGroupKey(effectiveIds, effectiveTitle, effectiveYear)
                val art = (directoryArtCache[showDir] ?: LocalArt()).mergeMissing(directoryArtCache[parentDir] ?: LocalArt())

                val acc = seriesBuckets.getOrPut(seriesKey) {
                    SeriesAccumulator(
                        id = stableItemId("s", library.id, seriesKey),
                        parsedTitle = effectiveTitle,
                        parsedYear = effectiveYear,
                        externalIds = effectiveIds,
                        nfo = showNfo,
                        art = art,
                    )
                }
                acc.externalIds = acc.externalIds.mergeMissing(effectiveIds)
                if (acc.nfo == null && showNfo != null) acc.nfo = showNfo
                acc.art = acc.art.mergeMissing(art)

                val epSeason = video.fileNfo?.season ?: parsed.season
                val epNum = video.fileNfo?.episode ?: parsed.episode
                val epKey = epSeason to epNum
                val epAcc = acc.episodes.getOrPut(epKey) {
                    EpisodeAccumulator(
                        season = epSeason,
                        episode = epNum,
                        endEpisode = parsed.endEpisode,
                        title = video.fileNfo?.title ?: parsed.episodeTitle,
                        overview = video.fileNfo?.overview,
                        airDate = video.fileNfo?.releaseDate ?: parsed.airDate,
                        runtimeMinutes = video.fileNfo?.runtimeMinutes,
                        rating = video.fileNfo?.rating,
                    )
                }
                if (parsed.endEpisode != null && (epAcc.endEpisode == null || parsed.endEpisode > epAcc.endEpisode!!)) {
                    epAcc.endEpisode = parsed.endEpisode
                }
                if (epAcc.files.none { it.relativePath.equals(mediaFile.relativePath, ignoreCase = true) }) {
                    epAcc.files += mediaFile
                }
            } else {
                val isDedicatedFolder = parentDir in dedicatedMovieDirs
                val movieNfo = video.fileNfo ?: if (isDedicatedFolder) directoryNfoCache["movie:$parentDir"] else null
                val effectiveTitle = movieNfo?.title ?: parsed.title
                val effectiveYear = movieNfo?.year ?: parsed.year
                val effectiveIds = (movieNfo?.externalIds ?: SmbExternalIds()).mergeMissing(parsed.externalIds)
                val movieKey = buildMovieGroupKey(effectiveIds, effectiveTitle, effectiveYear)
                val dirArt = if (isDedicatedFolder) directoryArtCache[parentDir] ?: LocalArt() else LocalArt()
                val art = video.fileArt.mergeMissing(dirArt)

                val acc = movieBuckets.getOrPut(movieKey) {
                    MovieAccumulator(
                        id = stableItemId("m", library.id, movieKey),
                        parsedTitle = effectiveTitle,
                        parsedYear = effectiveYear,
                        externalIds = effectiveIds,
                        nfo = movieNfo,
                        art = art,
                    )
                }
                acc.externalIds = acc.externalIds.mergeMissing(effectiveIds)
                if (acc.nfo == null && movieNfo != null) acc.nfo = movieNfo
                acc.art = acc.art.mergeMissing(art)
                if (acc.files.none { it.relativePath.equals(mediaFile.relativePath, ignoreCase = true) }) {
                    acc.files += mediaFile
                }
            }
        }

        // Build base movies & series, carrying over already-enriched TMDB metadata for unchanged items
        val baseMovies = movieBuckets.values.map { acc ->
            val prev = previousMoviesById[acc.id]
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            val metadata = if (prev != null && prev.metadata.tmdbEnriched) prev.metadata else nfoMeta
            val ids = acc.externalIds.mergeMissing(prev?.externalIds ?: SmbExternalIds())
            SmbIndexedMovie(
                id = acc.id,
                libraryId = library.id,
                parsedTitle = acc.parsedTitle,
                parsedYear = acc.parsedYear,
                externalIds = ids,
                metadata = metadata,
                files = acc.files.sortedWith(MEDIA_FILE_ORDER),
                localPosterPath = acc.art.poster,
                localBackdropPath = acc.art.backdrop,
                localLogoPath = acc.art.logo,
            )
        }

        val mergedSeriesBuckets = mergeSeriesBuckets(seriesBuckets.values)

        val baseSeries = mergedSeriesBuckets.map { acc ->
            val prev = previousSeriesById[acc.id]
            val prevEpisodes = prev?.episodes.orEmpty().associateBy { it.season to it.episode }
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            val metadata = if (prev != null && prev.metadata.tmdbEnriched) prev.metadata else nfoMeta
            val ids = acc.externalIds.mergeMissing(prev?.externalIds ?: SmbExternalIds())
            val episodes = acc.episodes.values
                .sortedWith(compareBy<EpisodeAccumulator> { it.season }.thenBy { it.episode })
                .map { ep ->
                    val prevEp = prevEpisodes[ep.season to ep.episode]
                    SmbIndexedEpisode(
                        id = "${acc.id}:s${ep.season}e${ep.episode}",
                        seriesId = acc.id,
                        season = ep.season,
                        episode = ep.episode,
                        endEpisode = ep.endEpisode,
                        title = prevEp?.title ?: ep.title,
                        overview = prevEp?.overview ?: ep.overview,
                        airDate = prevEp?.airDate ?: ep.airDate,
                        thumbnailUrl = prevEp?.thumbnailUrl,
                        runtimeMinutes = prevEp?.runtimeMinutes ?: ep.runtimeMinutes,
                        rating = prevEp?.rating ?: ep.rating,
                        files = ep.files.sortedWith(MEDIA_FILE_ORDER),
                    )
                }
            val seasonsWithNewEpisodes = acc.episodes.keys
                .filter { it !in prevEpisodes }
                .mapTo(mutableSetOf()) { it.first }
            SmbIndexedSeries(
                id = acc.id,
                libraryId = library.id,
                parsedTitle = acc.parsedTitle,
                parsedYear = acc.parsedYear,
                externalIds = ids,
                metadata = metadata,
                episodes = episodes,
                enrichedSeasons = prev?.enrichedSeasons.orEmpty() - seasonsWithNewEpisodes,
                localPosterPath = acc.art.poster,
                localBackdropPath = acc.art.backdrop,
                localLogoPath = acc.art.logo,
            )
        }

        // Enrich un-enriched items with TMDB (bounded concurrency inside enricher)
        val moviesToEnrich = baseMovies.count { !it.metadata.tmdbEnriched }
        val seriesToEnrich = baseSeries.count { !it.metadata.tmdbEnriched }
        val totalToEnrich = if (enricher.isConfigured()) moviesToEnrich + seriesToEnrich else 0
        val enrichedDone = atomic(0)

        if (totalToEnrich > 0) {
            onScanComplete(
                SmbIndexedLibrary(
                    libraryId = library.id,
                    name = library.name,
                    kind = library.kind,
                    movies = mergeEnrichedMovies(baseMovies).sortedBy { it.displayTitle.lowercase() },
                    series = mergeEnrichedSeries(baseSeries).sortedBy { it.displayTitle.lowercase() },
                    fileFingerprints = currentFingerprints,
                    indexedAtEpochMs = nowMs(),
                ),
            )
            onProgress(
                SmbIndexProgress(
                    connectionId = connectionId,
                    phase = SmbIndexPhase.ENRICHING,
                    scannedDirs = scannedDirs,
                    foundVideos = scannedVideos.size,
                    enrichedItems = 0,
                    totalToEnrich = totalToEnrich,
                ),
            )
        }

        val enrichedMovies = if (enricher.isConfigured()) {
            coroutineScope {
                baseMovies.map { movie ->
                    async {
                        if (movie.metadata.tmdbEnriched) return@async movie
                        val enriched = enricher.enrichMovie(
                            title = movie.parsedTitle,
                            year = movie.parsedYear,
                            existingIds = movie.externalIds,
                            existingMetadata = movie.metadata,
                        )
                        val done = enrichedDone.incrementAndGet()
                        onProgress(
                            SmbIndexProgress(
                                connectionId = connectionId,
                                phase = SmbIndexPhase.ENRICHING,
                                scannedDirs = scannedDirs,
                                foundVideos = scannedVideos.size,
                                enrichedItems = done,
                                totalToEnrich = totalToEnrich,
                            ),
                        )
                        if (enriched != null) {
                            movie.copy(externalIds = enriched.externalIds, metadata = enriched.metadata)
                        } else {
                            movie
                        }
                    }
                }.awaitAll()
            }
        } else {
            baseMovies
        }

        val enrichedSeries = if (enricher.isConfigured()) {
            coroutineScope {
                baseSeries.map { series ->
                    async {
                        if (series.metadata.tmdbEnriched) return@async series
                        val enriched = enricher.enrichSeries(
                            title = series.parsedTitle,
                            year = series.parsedYear,
                            existingIds = series.externalIds,
                            existingMetadata = series.metadata,
                        )
                        val done = enrichedDone.incrementAndGet()
                        onProgress(
                            SmbIndexProgress(
                                connectionId = connectionId,
                                phase = SmbIndexPhase.ENRICHING,
                                scannedDirs = scannedDirs,
                                foundVideos = scannedVideos.size,
                                enrichedItems = done,
                                totalToEnrich = totalToEnrich,
                            ),
                        )
                        if (enriched != null) {
                            series.copy(externalIds = enriched.externalIds, metadata = enriched.metadata)
                        } else {
                            series
                        }
                    }
                }.awaitAll()
            }
        } else {
            baseSeries
        }

        val finalMovies = mergeEnrichedMovies(enrichedMovies)
        val finalSeries = mergeEnrichedSeries(enrichedSeries)

        return SmbIndexedLibrary(
            libraryId = library.id,
            name = library.name,
            kind = library.kind,
            movies = finalMovies.sortedBy { it.displayTitle.lowercase() },
            series = finalSeries.sortedBy { it.displayTitle.lowercase() },
            fileFingerprints = currentFingerprints,
            indexedAtEpochMs = nowMs(),
        )
    }

    private fun allEnriched(library: SmbIndexedLibrary): Boolean =
        library.movies.all { it.metadata.tmdbEnriched } && library.series.all { it.metadata.tmdbEnriched }

    private fun relativeToRoot(fullPath: String, rootPath: String): String {
        val normFull = normalizeSmbRelativePath(fullPath)
        val normRoot = normalizeSmbRelativePath(rootPath)
        if (normRoot.isEmpty()) return normFull
        return if (normFull.startsWith("$normRoot/", ignoreCase = true)) {
            normFull.substring(normRoot.length + 1)
        } else {
            normFull
        }
    }

    private fun detectDirectoryLocalArt(imageFiles: List<SmbFileEntry>): LocalArt {
        var poster: String? = null
        var backdrop: String? = null
        var logo: String? = null
        for (file in imageFiles) {
            val stem = file.name.lowercase().substringBeforeLast('.')
            when {
                poster == null && stem in POSTER_STEMS -> poster = file.relativePath
                backdrop == null && stem in BACKDROP_STEMS -> backdrop = file.relativePath
                logo == null && stem in LOGO_STEMS -> logo = file.relativePath
            }
        }
        return LocalArt(poster, backdrop, logo)
    }

    private fun detectFileLocalArt(videoStem: String, imageFiles: List<SmbFileEntry>): LocalArt {
        val stemLower = videoStem.lowercase()
        var poster: String? = null
        var backdrop: String? = null
        var logo: String? = null
        for (file in imageFiles) {
            val imgStem = file.name.lowercase().substringBeforeLast('.')
            when {
                poster == null && (imgStem == "$stemLower-poster" || imgStem == stemLower) -> poster = file.relativePath
                backdrop == null && (imgStem == "$stemLower-fanart" || imgStem == "$stemLower-backdrop") -> backdrop = file.relativePath
                logo == null && (imgStem == "$stemLower-clearlogo" || imgStem == "$stemLower-logo") -> logo = file.relativePath
            }
        }
        return LocalArt(poster, backdrop, logo)
    }

    private fun buildMovieGroupKey(ids: SmbExternalIds, title: String, year: Int?): String = when {
        ids.tmdb != null -> "tmdb:${ids.tmdb}"
        ids.imdb != null -> "imdb:${ids.imdb}"
        else -> "${SmbFilenameParser.normalizeTitleKey(title)}|${year ?: ""}"
    }

    private fun buildSeriesGroupKey(ids: SmbExternalIds, title: String, year: Int?): String = when {
        ids.tmdb != null -> "tmdb:${ids.tmdb}"
        ids.tvdb != null -> "tvdb:${ids.tvdb}"
        ids.imdb != null -> "imdb:${ids.imdb}"
        else -> "${SmbFilenameParser.normalizeSeriesTitleKey(title)}|${year ?: ""}"
    }

    private fun ParsedNfoMetadata.toRichMetadata(): SmbRichMetadata = SmbRichMetadata(
        title = title,
        originalTitle = originalTitle,
        year = year,
        releaseDate = releaseDate,
        overview = overview,
        rating = rating,
        ageRating = ageRating,
        runtimeMinutes = runtimeMinutes,
        genres = genres,
        directors = directors,
        writers = writers,
        cast = cast,
        tmdbEnriched = false,
    )

    private data class ScannedVideo(
        val entry: SmbFileEntry,
        val dirPath: String,
        val relativeToLibrary: String,
        val subtitles: List<SmbSubtitleFile>,
        val fileNfo: ParsedNfoMetadata?,
        val fileArt: LocalArt = LocalArt(),
    )

    private data class LocalArt(
        val poster: String? = null,
        val backdrop: String? = null,
        val logo: String? = null,
    ) {
        fun mergeMissing(other: LocalArt): LocalArt = LocalArt(
            poster = poster ?: other.poster,
            backdrop = backdrop ?: other.backdrop,
            logo = logo ?: other.logo,
        )
    }

    private fun mergeSeriesBuckets(buckets: Collection<SeriesAccumulator>): List<SeriesAccumulator> {
        if (buckets.size <= 1) return buckets.toList()
        val merged = mutableListOf<SeriesAccumulator>()
        for (incoming in buckets) {
            val incSeasons = incoming.episodes.keys.mapTo(mutableSetOf()) { it.first }
            val existing = merged.firstOrNull { target ->
                val targetSeasons = target.episodes.keys.mapTo(mutableSetOf()) { it.first }
                smbSeriesCanMerge(
                    aIds = target.externalIds,
                    aTitle = target.nfo?.title ?: target.parsedTitle,
                    aYear = target.nfo?.year ?: target.parsedYear,
                    aSeasons = targetSeasons,
                    bIds = incoming.externalIds,
                    bTitle = incoming.nfo?.title ?: incoming.parsedTitle,
                    bYear = incoming.nfo?.year ?: incoming.parsedYear,
                    bSeasons = incSeasons,
                )
            }
            if (existing == null) {
                merged += incoming
            } else {
                existing.parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull()
                existing.externalIds = existing.externalIds.mergeMissing(incoming.externalIds)
                if (existing.nfo == null && incoming.nfo != null) existing.nfo = incoming.nfo
                existing.art = existing.art.mergeMissing(incoming.art)
                for ((epKey, incEp) in incoming.episodes) {
                    val targetEp = existing.episodes[epKey]
                    if (targetEp == null) {
                        existing.episodes[epKey] = incEp
                    } else {
                        if (incEp.endEpisode != null && (targetEp.endEpisode == null || incEp.endEpisode!! > targetEp.endEpisode!!)) {
                            targetEp.endEpisode = incEp.endEpisode
                        }
                        if (targetEp.title.isNullOrBlank()) targetEp.title = incEp.title
                        if (targetEp.overview.isNullOrBlank()) targetEp.overview = incEp.overview
                        if (targetEp.airDate.isNullOrBlank()) targetEp.airDate = incEp.airDate
                        if (targetEp.runtimeMinutes == null) targetEp.runtimeMinutes = incEp.runtimeMinutes
                        if (targetEp.rating == null) targetEp.rating = incEp.rating
                        for (file in incEp.files) {
                            if (targetEp.files.none { it.relativePath.equals(file.relativePath, ignoreCase = true) }) {
                                targetEp.files += file
                            }
                        }
                    }
                }
            }
        }
        return merged
    }

    private fun mergeEnrichedSeries(series: List<SmbIndexedSeries>): List<SmbIndexedSeries> {
        if (series.size <= 1) return series
        val merged = mutableListOf<SmbIndexedSeries>()
        for (incoming in series) {
            val incSeasons = incoming.episodes.mapTo(mutableSetOf()) { it.season }
            val incomingTitles = listOfNotNull(
                incoming.displayTitle,
                incoming.parsedTitle,
                incoming.metadata.originalTitle,
            ).distinct()
            val matchIndex = merged.indexOfFirst { existing ->
                val exSeasons = existing.episodes.mapTo(mutableSetOf()) { it.season }
                val existingTitles = listOfNotNull(
                    existing.displayTitle,
                    existing.parsedTitle,
                    existing.metadata.originalTitle,
                ).distinct()
                existingTitles.any { exTitle ->
                    incomingTitles.any { incTitle ->
                        smbSeriesCanMerge(
                            aIds = existing.externalIds,
                            aTitle = exTitle,
                            aYear = existing.displayYear,
                            aSeasons = exSeasons,
                            bIds = incoming.externalIds,
                            bTitle = incTitle,
                            bYear = incoming.displayYear,
                            bSeasons = incSeasons,
                        )
                    }
                }
            }
            if (matchIndex < 0) {
                merged += incoming
            } else {
                merged[matchIndex] = combineIndexedSeries(merged[matchIndex], incoming)
            }
        }
        return merged
    }

    private fun combineIndexedSeries(first: SmbIndexedSeries, second: SmbIndexedSeries): SmbIndexedSeries {
        val preferSecond = !first.metadata.tmdbEnriched && second.metadata.tmdbEnriched ||
            (first.metadata.tmdbEnriched == second.metadata.tmdbEnriched && second.episodes.size > first.episodes.size)
        val primary = if (preferSecond) second else first
        val secondary = if (preferSecond) first else second
        val primaryId = first.id

        val epMap = linkedMapOf<Pair<Int, Int>, SmbIndexedEpisode>()
        fun absorbEpisode(ep: SmbIndexedEpisode) {
            val key = ep.season to ep.episode
            val current = epMap[key]
            if (current == null) {
                epMap[key] = ep.copy(id = "${primaryId}:s${ep.season}e${ep.episode}", seriesId = primaryId)
            } else {
                val combinedFiles = (current.files + ep.files)
                    .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                    .sortedWith(MEDIA_FILE_ORDER)
                val endEp = listOfNotNull(current.endEpisode, ep.endEpisode).maxOrNull()
                epMap[key] = current.copy(
                    endEpisode = endEp,
                    title = current.title?.takeIf { it.isNotBlank() } ?: ep.title,
                    overview = current.overview?.takeIf { it.isNotBlank() } ?: ep.overview,
                    airDate = current.airDate?.takeIf { it.isNotBlank() } ?: ep.airDate,
                    thumbnailUrl = current.thumbnailUrl ?: ep.thumbnailUrl,
                    runtimeMinutes = current.runtimeMinutes ?: ep.runtimeMinutes,
                    rating = current.rating ?: ep.rating,
                    files = combinedFiles,
                )
            }
        }
        primary.episodes.forEach(::absorbEpisode)
        secondary.episodes.forEach(::absorbEpisode)

        val firstSeasons = first.episodes.mapTo(mutableSetOf()) { it.season }
        val secondSeasons = second.episodes.mapTo(mutableSetOf()) { it.season }
        val combinedEnrichedSeasons = buildSet {
            for (s in firstSeasons + secondSeasons) {
                val okFirst = s !in firstSeasons || s in first.enrichedSeasons
                val okSecond = s !in secondSeasons || s in second.enrichedSeasons
                if (okFirst && okSecond) add(s)
            }
        }

        return primary.copy(
            id = primaryId,
            parsedYear = listOfNotNull(first.parsedYear, second.parsedYear).minOrNull(),
            externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
            metadata = primary.metadata.mergeMissingMetadata(secondary.metadata),
            episodes = epMap.values.sortedWith(compareBy<SmbIndexedEpisode> { it.season }.thenBy { it.episode }),
            enrichedSeasons = combinedEnrichedSeasons,
            localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
            localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
            localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
        )
    }

    private fun mergeEnrichedMovies(movies: List<SmbIndexedMovie>): List<SmbIndexedMovie> {
        if (movies.size <= 1) return movies
        val merged = mutableListOf<SmbIndexedMovie>()
        for (incoming in movies) {
            val matchIndex = merged.indexOfFirst { existing ->
                val conflict = (existing.externalIds.tmdb != null && incoming.externalIds.tmdb != null && existing.externalIds.tmdb != incoming.externalIds.tmdb) ||
                    (existing.externalIds.imdb != null && incoming.externalIds.imdb != null && !existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                !conflict && (
                    (existing.externalIds.tmdb != null && existing.externalIds.tmdb == incoming.externalIds.tmdb) ||
                        (existing.externalIds.imdb != null && existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                    )
            }
            if (matchIndex < 0) {
                merged += incoming
            } else {
                val existing = merged[matchIndex]
                val preferIncoming = !existing.metadata.tmdbEnriched && incoming.metadata.tmdbEnriched
                val primary = if (preferIncoming) incoming else existing
                val secondary = if (preferIncoming) existing else incoming
                val combinedFiles = (existing.files + incoming.files)
                    .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                    .sortedWith(MEDIA_FILE_ORDER)
                merged[matchIndex] = primary.copy(
                    id = existing.id,
                    parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull(),
                    externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
                    metadata = primary.metadata.mergeMissingMetadata(secondary.metadata),
                    files = combinedFiles,
                    localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
                    localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
                    localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
                )
            }
        }
        return merged
    }

    private fun SmbRichMetadata.mergeMissingMetadata(other: SmbRichMetadata): SmbRichMetadata = copy(
        title = title?.takeIf { it.isNotBlank() } ?: other.title,
        originalTitle = originalTitle?.takeIf { it.isNotBlank() } ?: other.originalTitle,
        year = year ?: other.year,
        releaseDate = releaseDate?.takeIf { it.isNotBlank() } ?: other.releaseDate,
        endYear = endYear ?: other.endYear,
        status = status?.takeIf { it.isNotBlank() } ?: other.status,
        overview = overview?.takeIf { it.isNotBlank() } ?: other.overview,
        rating = rating ?: other.rating,
        ageRating = ageRating?.takeIf { it.isNotBlank() } ?: other.ageRating,
        runtimeMinutes = runtimeMinutes ?: other.runtimeMinutes,
        genres = genres.ifEmpty { other.genres },
        directors = directors.ifEmpty { other.directors },
        writers = writers.ifEmpty { other.writers },
        cast = cast.ifEmpty { other.cast },
        posterUrl = posterUrl ?: other.posterUrl,
        backdropUrl = backdropUrl ?: other.backdropUrl,
        logoUrl = logoUrl ?: other.logoUrl,
        tmdbEnriched = tmdbEnriched || other.tmdbEnriched,
    )

    private class MovieAccumulator(
        val id: String,
        val parsedTitle: String,
        val parsedYear: Int?,
        var externalIds: SmbExternalIds,
        var nfo: ParsedNfoMetadata?,
        var art: LocalArt,
        val files: MutableList<SmbMediaFile> = mutableListOf(),
    )

    private class SeriesAccumulator(
        val id: String,
        val parsedTitle: String,
        var parsedYear: Int?,
        var externalIds: SmbExternalIds,
        var nfo: ParsedNfoMetadata?,
        var art: LocalArt,
        val episodes: MutableMap<Pair<Int, Int>, EpisodeAccumulator> = linkedMapOf(),
    )

    private class EpisodeAccumulator(
        val season: Int,
        val episode: Int,
        var endEpisode: Int?,
        var title: String?,
        var overview: String?,
        var airDate: String?,
        var runtimeMinutes: Int?,
        var rating: Double?,
        val files: MutableList<SmbMediaFile> = mutableListOf(),
    )

    companion object {
        private const val MAX_SCAN_DEPTH = 8
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        private val POSTER_STEMS = setOf("poster", "folder", "cover", "movie")
        private val BACKDROP_STEMS = setOf("fanart", "backdrop", "background")
        private val LOGO_STEMS = setOf("clearlogo", "logo")

        private val MEDIA_FILE_ORDER = compareByDescending<SmbMediaFile> { resolutionRank(it.resolution) }
            .thenByDescending { it.sizeBytes }
            .thenBy { it.fileName.lowercase() }

        private fun resolutionRank(resolution: String?): Int = when (resolution) {
            "4K" -> 4
            "1080p" -> 3
            "720p" -> 2
            "480p" -> 1
            else -> 0
        }

        internal fun stableItemId(prefix: String, libraryId: String, key: String): String {
            val hash = fnv1a64("$libraryId|$key")
            return "$prefix-${hash.toULong().toString(16)}"
        }

        private fun fnv1a64(input: String): Long {
            var hash = -0x340d631b7bdddcdbL
            for (byte in input.encodeToByteArray()) {
                hash = hash xor (byte.toLong() and 0xffL)
                hash *= 0x100000001b3L
            }
            return hash
        }
    }
}
