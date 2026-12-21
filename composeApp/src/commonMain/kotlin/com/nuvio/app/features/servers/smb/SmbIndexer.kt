package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
        excludedPaths: Set<String> = emptySet(),
        onProgress: (SmbIndexProgress) -> Unit = {},
        onScanComplete: (suspend (SmbIndexedLibrary) -> Unit)? = null,
        previousNfoCacheOverride: Map<String, ParsedNfoMetadata>? = null,
        retryNegativeCache: Boolean = false,
        forceRebuildMetadata: Boolean = false,
    ): SmbIndexedLibrary {
        val libraryRoot = normalizeSmbRelativePath(library.id)
        val normalizedExcluded = excludedPaths
            .map { normalizeSmbRelativePath(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        fun isExcludedDir(dirPath: String): Boolean {
            if (normalizedExcluded.isEmpty()) return false
            val norm = normalizeSmbRelativePath(dirPath).lowercase()
            if (norm.isEmpty()) return false
            return normalizedExcluded.any { excl -> norm == excl || norm.startsWith("$excl/") }
        }

        val walkStateLock = SynchronizedObject()
        val walkSemaphore = Semaphore(WALK_CONCURRENCY)
        val scannedVideos = mutableListOf<ScannedVideo>()
        val directoryNfoCache = mutableMapOf<String, ParsedNfoMetadata?>()
        val directoryArtCache = mutableMapOf<String, LocalArt>()
        val auxiliaryFingerprints = linkedMapOf<String, SmbFileFingerprint>()
        val currentNfoCache = linkedMapOf<String, ParsedNfoMetadata>()
        val visitedDirs = mutableSetOf<String>()
        val seenVideoPaths = mutableSetOf<String>()
        val walkStartedMs = nowMs()
        val scannedDirsCounter = atomic(0)
        val foundVideosCounter = atomic(0)
        val nfoReadsCounter = atomic(0)

        val previousFingerprints = previous?.fileFingerprints.orEmpty()
        val previousNfoCache = previousNfoCacheOverride ?: previous?.nfoCache.orEmpty()

        suspend fun readOrReuseNfo(entry: SmbFileEntry): ParsedNfoMetadata? {
            val fp = SmbFileFingerprint(entry.sizeBytes, entry.lastModifiedEpochMs)
            val prevFp = previousFingerprints[entry.relativePath]
            if (prevFp != null && prevFp == fp && entry.relativePath in previousNfoCache) {
                val cached = previousNfoCache[entry.relativePath]
                if (cached != null) {
                    val slim = cached.slimForCache()
                    synchronized(walkStateLock) {
                        if (currentNfoCache.size < MAX_NFO_CACHE_ENTRIES) {
                            currentNfoCache[entry.relativePath] = slim
                        }
                    }
                    return slim
                }
                return null
            }
            nfoReadsCounter.incrementAndGet()
            val parsed = walkSemaphore.withPermit {
                runCatching { transport.readTextFile(location, credentials, entry.relativePath)?.let(SmbNfoParser::parse) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            }
            if (parsed != null) {
                val slim = parsed.slimForCache()
                synchronized(walkStateLock) {
                    if (currentNfoCache.size < MAX_NFO_CACHE_ENTRIES) {
                        currentNfoCache[entry.relativePath] = slim
                    }
                }
            }
            return parsed
        }

        suspend fun processDirectory(relativeDir: String, depth: Int): List<Pair<String, Int>> {
            if (depth > MAX_SCAN_DEPTH) return emptyList()
            if (depth > 0 && isExcludedDir(relativeDir)) return emptyList()
            val dirKey = relativeDir.lowercase()
            val shouldVisit = synchronized(walkStateLock) { visitedDirs.add(dirKey) }
            if (!shouldVisit) return emptyList()

            val entries = try {
                walkSemaphore.withPermit {
                    transport.listDirectory(location, credentials, relativeDir)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Propagate failures on the library root itself so connectivity/auth errors surface clearly.
                if (depth == 0) throw error
                log.w { "Skipping unreadable SMB directory '$relativeDir': ${error.message}" }
                return emptyList()
            }

            val dirs = entries.filter { it.isDirectory }
            val files = entries.filterNot { it.isDirectory }

            val videos = files.filter { SmbFilenameParser.isVideoFile(it.name) && !SmbFilenameParser.isJunkVideoFile(it.name, it.sizeBytes) }
            val siblingSubs = files.filter { SmbFilenameParser.isSubtitleFile(it.name) }
            val nfoFiles = files.filter { it.name.endsWith(".nfo", ignoreCase = true) }
            val imageFiles = files.filter { it.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }

            val nfoByStem = HashMap<String, SmbFileEntry>(nfoFiles.size).apply {
                for (nfo in nfoFiles) {
                    val key = nfo.name.substringBeforeLast('.').lowercase()
                    if (key !in this) this[key] = nfo
                }
            }
            val imageByStem = HashMap<String, SmbFileEntry>(imageFiles.size).apply {
                for (img in imageFiles) {
                    val key = img.name.substringBeforeLast('.').lowercase()
                    if (key !in this) this[key] = img
                }
            }

            val localDirArt = detectDirectoryLocalArt(imageFiles)

            // Collect directory-level NFO (tvshow.nfo or movie.nfo)
            val showNfoEntry = nfoByStem["tvshow"]
            val showNfo = showNfoEntry?.let { readOrReuseNfo(it) }
            val movieNfoEntry = nfoByStem["movie"]
            val movieNfo = movieNfoEntry?.let { readOrReuseNfo(it) }

            // Collect sidecar subtitles from Subs/ or Subtitles/ subdirectories
            val subDirSubtitles = mutableListOf<SmbFileEntry>()
            if (videos.isNotEmpty()) {
                for (subDir in dirs.filter { it.name.trim().lowercase() in SmbFilenameParser.SUBTITLE_DIR_NAMES }) {
                    val subEntries = walkSemaphore.withPermit {
                        runCatching { transport.listDirectory(location, credentials, subDir.relativePath) }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrNull()
                            .orEmpty()
                    }
                    subEntries
                        .filter { !it.isDirectory && SmbFilenameParser.isSubtitleFile(it.name) }
                        .forEach { sub -> subDirSubtitles += sub }
                }
            }

            val localScannedVideos = mutableListOf<ScannedVideo>()
            for (video in videos) {
                val videoPathKey = normalizeSmbRelativePath(video.relativePath).lowercase()
                val added = synchronized(walkStateLock) { seenVideoPaths.add(videoPathKey) }
                if (!added) continue
                val stemLower = video.name.substringBeforeLast('.').lowercase()
                val matchingNfo = nfoByStem[stemLower]?.let { readOrReuseNfo(it) }

                val subtitles = SmbFilenameParser.matchSidecarSubtitles(
                    videoFileName = video.name,
                    siblingSubtitles = siblingSubs,
                    subDirSubtitles = subDirSubtitles,
                    singleVideoInDir = videos.size == 1,
                )

                val fileArt = detectFileLocalArt(stemLower, imageByStem)

                localScannedVideos += ScannedVideo(
                    entry = video,
                    dirPath = relativeDir,
                    relativeToLibrary = relativeToRoot(video.relativePath, libraryRoot),
                    subtitles = subtitles,
                    fileNfo = matchingNfo,
                    fileArt = fileArt,
                )
            }

            synchronized(walkStateLock) {
                siblingSubs.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                nfoFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                imageFiles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                subDirSubtitles.forEach { auxiliaryFingerprints[it.relativePath] = SmbFileFingerprint(it.sizeBytes, it.lastModifiedEpochMs) }
                directoryArtCache[relativeDir] = localDirArt
                if (showNfoEntry != null) directoryNfoCache["show:$relativeDir"] = showNfo
                if (movieNfoEntry != null) directoryNfoCache["movie:$relativeDir"] = movieNfo
                scannedVideos.addAll(localScannedVideos)
            }

            val dirsDone = scannedDirsCounter.incrementAndGet()
            val videosDone = foundVideosCounter.addAndGet(localScannedVideos.size)

            onProgress(
                SmbIndexProgress(
                    connectionId = connectionId,
                    phase = SmbIndexPhase.SCANNING,
                    scannedDirs = dirsDone,
                    foundVideos = videosDone,
                ),
            )

            if (depth >= MAX_SCAN_DEPTH) return emptyList()
            return dirs
                .filter { !SmbFilenameParser.isIgnoredDirectory(it.name) && !isExcludedDir(it.relativePath) }
                .map { it.relativePath to (depth + 1) }
        }

        // Bounded iterative BFS/work-queue walk: prevents pinning thousands of suspended coroutine frames
        // on deep/wide NAS directory trees (critical on 2 GB RAM Android TV boxes).
        val initialChildren = processDirectory(libraryRoot, depth = 0)
        if (initialChildren.isNotEmpty()) {
            val workQueue = Channel<Pair<String, Int>>(Channel.UNLIMITED)
            val pendingWork = atomic(initialChildren.size)
            for (child in initialChildren) {
                workQueue.trySend(child)
            }
            val workerCount = minOf(WALK_CONCURRENCY, initialChildren.size)
            coroutineScope {
                repeat(workerCount) {
                    launch {
                        for ((dirPath, dirDepth) in workQueue) {
                            try {
                                val nextChildren = processDirectory(dirPath, dirDepth)
                                if (nextChildren.isNotEmpty()) {
                                    pendingWork.addAndGet(nextChildren.size)
                                    for (child in nextChildren) {
                                        workQueue.trySend(child)
                                    }
                                }
                            } finally {
                                if (pendingWork.decrementAndGet() == 0) {
                                    workQueue.close()
                                }
                            }
                        }
                    }
                }
            }
        }

        // Sort deterministically regardless of concurrent directory walk completion order.
        scannedVideos.sortBy { it.entry.relativePath }
        val scannedDirs = scannedDirsCounter.value

        val currentFingerprints = linkedMapOf<String, SmbFileFingerprint>().apply {
            scannedVideos.forEach {
                put(it.entry.relativePath, SmbFileFingerprint(it.entry.sizeBytes, it.entry.lastModifiedEpochMs))
            }
            auxiliaryFingerprints.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
        }

        val scanCompletedNow = nowMs()
        val walkMs = (scanCompletedNow - walkStartedMs).coerceAtLeast(0L)

        // Fast path: if fingerprints are identical and previous index is already settled (or TMDB isn't configured),
        // and no cached entry has a stale season-folder-like parsed title (e.g. "1° Serie" / "1' Season"), reuse!
        if (!forceRefresh &&
            !forceRebuildMetadata &&
            previous != null &&
            previous.kind == library.kind &&
            previous.fileFingerprints == currentFingerprints &&
            !hasStaleSeasonTitledItem(previous) &&
            (!enricher.isConfigured() || allSettled(previous, scanCompletedNow, retryNegativeCache))
        ) {
            val slimCache = currentNfoCache.ifEmpty {
                previousNfoCache.entries.take(MAX_NFO_CACHE_ENTRIES).associate { (k, v) -> k to v.slimForCache() }
            }
            log.i {
                "SMB scan fast-path '${library.name}': walkMs=$walkMs enrichMs=0 movies=${previous.movies.size} series=${previous.series.size} nfoReads=${nfoReadsCounter.value}"
            }
            return previous.copy(
                name = library.name,
                nfoCache = slimCache,
                indexedAtEpochMs = scanCompletedNow,
            )
        }

        // Index previous movies and series by ID (plus normalized file relativePath fallback for merged buckets)
        val previousMoviesById = previous?.movies.orEmpty().associateBy { it.id }
        val previousMovieByPath = HashMap<String, SmbIndexedMovie>().apply {
            previous?.movies.orEmpty().forEach { movie ->
                movie.files.forEach { file ->
                    val key = normalizeSmbRelativePath(file.relativePath).lowercase()
                    if (key !in this) this[key] = movie
                }
            }
        }
        val previousSeriesById = previous?.series.orEmpty().associateBy { it.id }
        val previousSeriesByPath = HashMap<String, SmbIndexedSeries>().apply {
            previous?.series.orEmpty().forEach { series ->
                series.episodes.forEach { ep ->
                    ep.files.forEach { file ->
                        val key = normalizeSmbRelativePath(file.relativePath).lowercase()
                        if (key !in this) this[key] = series
                    }
                }
            }
        }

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

        // Build base movies & series, carrying over already-enriched TMDB metadata & negative lookup timestamps
        val baseMovieRebuildInputs = ArrayList<Pair<SmbExternalIds, SmbRichMetadata>>(movieBuckets.size)
        val baseMovies = movieBuckets.values.map { acc ->
            val prev = previousMoviesById[acc.id]
                ?: acc.files.firstNotNullOfOrNull { file ->
                    previousMovieByPath[normalizeSmbRelativePath(file.relativePath).lowercase()]
                        ?.takeIf { candidate ->
                            canCarryOverByPath(
                                accTitle = acc.parsedTitle,
                                accIds = acc.externalIds,
                                candidateTitle = candidate.parsedTitle,
                                candidateIds = candidate.externalIds,
                                isSeries = false,
                            )
                        }
                }
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            baseMovieRebuildInputs += acc.externalIds to nfoMeta
            val metadata = when {
                prev != null && prev.metadata.tmdbEnriched -> {
                    if (retryNegativeCache && prev.metadata.posterUrl.isNullOrBlank() && acc.art.poster.isNullOrBlank()) {
                        prev.metadata.copy(tmdbEnriched = false, tmdbLastAttemptEpochMs = null)
                    } else {
                        prev.metadata
                    }
                }
                prev != null -> {
                    val merged = nfoMeta.mergeMissingMetadata(prev.metadata)
                    if (retryNegativeCache || forceRebuildMetadata) merged.copy(tmdbLastAttemptEpochMs = null) else merged
                }
                else -> nfoMeta
            }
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

        val baseSeriesRebuildInputs = ArrayList<Pair<SmbExternalIds, SmbRichMetadata>>(mergedSeriesBuckets.size)
        val baseSeries = mergedSeriesBuckets.map { acc ->
            val prev = previousSeriesById[acc.id]
                ?: acc.episodes.values.firstNotNullOfOrNull { ep ->
                    ep.files.firstNotNullOfOrNull { file ->
                        previousSeriesByPath[normalizeSmbRelativePath(file.relativePath).lowercase()]
                            ?.takeIf { candidate ->
                                canCarryOverByPath(
                                    accTitle = acc.parsedTitle,
                                    accIds = acc.externalIds,
                                    candidateTitle = candidate.parsedTitle,
                                    candidateIds = candidate.externalIds,
                                    isSeries = true,
                                )
                            }
                    }
                }
            val prevEpisodes = prev?.episodes.orEmpty().associateBy { it.season to it.episode }
            val nfoMeta = acc.nfo?.toRichMetadata() ?: SmbRichMetadata()
            baseSeriesRebuildInputs += acc.externalIds to nfoMeta
            val metadata = when {
                prev != null && prev.metadata.tmdbEnriched -> {
                    if (retryNegativeCache && prev.metadata.posterUrl.isNullOrBlank() && acc.art.poster.isNullOrBlank()) {
                        prev.metadata.copy(tmdbEnriched = false, tmdbLastAttemptEpochMs = null)
                    } else {
                        prev.metadata
                    }
                }
                prev != null -> {
                    val merged = nfoMeta.mergeMissingMetadata(prev.metadata)
                    if (retryNegativeCache || forceRebuildMetadata) merged.copy(tmdbLastAttemptEpochMs = null) else merged
                }
                else -> nfoMeta
            }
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

        // Enrich un-enriched items with TMDB using a single fixed worker pool across movies & series
        val enrichNow = nowMs()
        val tasks = if (enricher.isConfigured()) {
            buildList {
                baseMovies.forEachIndexed { idx, movie ->
                    if (needsTmdbEnrichment(movie.metadata, movie.localPosterPath, enrichNow, forceRebuildMetadata, retryNegativeCache)) {
                        add(EnrichTask(isMovie = true, index = idx))
                    }
                }
                baseSeries.forEachIndexed { idx, series ->
                    if (needsTmdbEnrichment(series.metadata, series.localPosterPath, enrichNow, forceRebuildMetadata, retryNegativeCache)) {
                        add(EnrichTask(isMovie = false, index = idx))
                    }
                }
            }
        } else {
            emptyList()
        }
        val totalToEnrich = tasks.size
        val enrichedDone = atomic(0)

        if (totalToEnrich > 0) {
            if (onScanComplete != null) {
                onScanComplete(
                    SmbIndexedLibrary(
                        libraryId = library.id,
                        name = library.name,
                        kind = library.kind,
                        movies = mergeEnrichedMovies(baseMovies).sortedBy { it.displayTitle.lowercase() },
                        series = mergeEnrichedSeries(baseSeries).sortedBy { it.displayTitle.lowercase() },
                        fileFingerprints = currentFingerprints,
                        nfoCache = currentNfoCache,
                        indexedAtEpochMs = nowMs(),
                    ),
                )
            }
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

        val enrichedMovies = baseMovies.toMutableList()
        val enrichedSeries = baseSeries.toMutableList()
        if (tasks.isNotEmpty()) {
            val resultLock = SynchronizedObject()
            val nextTaskIndex = atomic(0)
            val workerCount = minOf(ENRICH_WORKER_COUNT, tasks.size)
            coroutineScope {
                repeat(workerCount) {
                    launch {
                        while (true) {
                            val taskIdx = nextTaskIndex.getAndIncrement()
                            if (taskIdx >= tasks.size) break
                            val task = tasks[taskIdx]
                            if (task.isMovie) {
                                val movie = baseMovies[task.index]
                                val (enrichIds, enrichMeta) = if (forceRebuildMetadata) {
                                    baseMovieRebuildInputs[task.index]
                                } else {
                                    movie.externalIds to movie.metadata
                                }
                                val attempt = enricher.enrichMovieAttempt(
                                    title = movie.parsedTitle,
                                    year = movie.parsedYear,
                                    existingIds = enrichIds,
                                    existingMetadata = enrichMeta,
                                )
                                val updated = when (attempt) {
                                    is SmbEnrichAttempt.Enriched -> movie.copy(
                                        externalIds = attempt.result.externalIds,
                                        metadata = attempt.result.metadata,
                                    )
                                    SmbEnrichAttempt.NotFound -> movie.copy(
                                        metadata = movie.metadata.copy(tmdbLastAttemptEpochMs = nowMs()),
                                    )
                                    SmbEnrichAttempt.TransientFailure -> movie
                                }
                                synchronized(resultLock) { enrichedMovies[task.index] = updated }
                            } else {
                                val series = baseSeries[task.index]
                                val (enrichIds, enrichMeta) = if (forceRebuildMetadata) {
                                    baseSeriesRebuildInputs[task.index]
                                } else {
                                    series.externalIds to series.metadata
                                }
                                val attempt = enricher.enrichSeriesAttempt(
                                    title = series.parsedTitle,
                                    year = series.parsedYear,
                                    existingIds = enrichIds,
                                    existingMetadata = enrichMeta,
                                )
                                val updated = when (attempt) {
                                    is SmbEnrichAttempt.Enriched -> series.copy(
                                        externalIds = attempt.result.externalIds,
                                        metadata = attempt.result.metadata,
                                    )
                                    SmbEnrichAttempt.NotFound -> series.copy(
                                        metadata = series.metadata.copy(tmdbLastAttemptEpochMs = nowMs()),
                                    )
                                    SmbEnrichAttempt.TransientFailure -> series
                                }
                                synchronized(resultLock) { enrichedSeries[task.index] = updated }
                            }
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
                        }
                    }
                }
            }
        }

        val finalMovies = mergeEnrichedMovies(enrichedMovies)
        val finalSeries = mergeEnrichedSeries(enrichedSeries)
        val finishedAtMs = nowMs()
        val enrichMs = if (tasks.isNotEmpty()) (finishedAtMs - enrichNow).coerceAtLeast(0L) else 0L
        log.i {
            "SMB scan complete '${library.name}': walkMs=$walkMs enrichMs=$enrichMs movies=${finalMovies.size} series=${finalSeries.size} nfoReads=${nfoReadsCounter.value}"
        }

        return SmbIndexedLibrary(
            libraryId = library.id,
            name = library.name,
            kind = library.kind,
            movies = finalMovies.sortedBy { it.displayTitle.lowercase() },
            series = finalSeries.sortedBy { it.displayTitle.lowercase() },
            fileFingerprints = currentFingerprints,
            nfoCache = currentNfoCache,
            indexedAtEpochMs = finishedAtMs,
        )
    }

    private fun needsTmdbEnrichment(
        metadata: SmbRichMetadata,
        localPosterPath: String? = null,
        now: Long,
        forceRebuildMetadata: Boolean = false,
        retryNegativeCache: Boolean = false,
    ): Boolean {
        if (forceRebuildMetadata) return true
        if (retryNegativeCache) {
            return !metadata.tmdbEnriched || (metadata.posterUrl.isNullOrBlank() && localPosterPath.isNullOrBlank())
        }
        if (metadata.tmdbEnriched) return false
        val lastAttempt = metadata.tmdbLastAttemptEpochMs ?: return true
        return now < lastAttempt || (now - lastAttempt) >= TMDB_NEGATIVE_CACHE_TTL_MS
    }

    private fun allSettled(
        library: SmbIndexedLibrary,
        now: Long,
        retryNegativeCache: Boolean = false,
    ): Boolean =
        library.movies.none { needsTmdbEnrichment(it.metadata, it.localPosterPath, now, retryNegativeCache = retryNegativeCache) } &&
            library.series.none { needsTmdbEnrichment(it.metadata, it.localPosterPath, now, retryNegativeCache = retryNegativeCache) }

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

    private fun detectFileLocalArt(videoStemLower: String, imageByStem: Map<String, SmbFileEntry>): LocalArt {
        if (imageByStem.isEmpty()) return LocalArt()
        val poster = imageByStem["$videoStemLower-poster"]?.relativePath
            ?: imageByStem[videoStemLower]?.relativePath
        val backdrop = imageByStem["$videoStemLower-fanart"]?.relativePath
            ?: imageByStem["$videoStemLower-backdrop"]?.relativePath
        val logo = imageByStem["$videoStemLower-clearlogo"]?.relativePath
            ?: imageByStem["$videoStemLower-logo"]?.relativePath
        return LocalArt(poster, backdrop, logo)
    }

    private fun hasStaleSeasonTitledItem(library: SmbIndexedLibrary): Boolean =
        library.series.any { SmbFilenameParser.parseSeasonFolderNumber(it.parsedTitle) != null } ||
            library.movies.any { SmbFilenameParser.parseSeasonFolderNumber(it.parsedTitle) != null }

    private fun externalIdsConflict(a: SmbExternalIds, b: SmbExternalIds): Boolean =
        (a.tmdb != null && b.tmdb != null && a.tmdb != b.tmdb) ||
            (a.tvdb != null && b.tvdb != null && a.tvdb != b.tvdb) ||
            (a.imdb != null && b.imdb != null && !a.imdb.equals(b.imdb, ignoreCase = true))

    private fun externalIdsMatch(a: SmbExternalIds, b: SmbExternalIds): Boolean =
        (a.tmdb != null && a.tmdb == b.tmdb) ||
            (a.tvdb != null && a.tvdb == b.tvdb) ||
            (!a.imdb.isNullOrBlank() && a.imdb.equals(b.imdb, ignoreCase = true))

    private fun canCarryOverByPath(
        accTitle: String,
        accIds: SmbExternalIds,
        candidateTitle: String,
        candidateIds: SmbExternalIds,
        isSeries: Boolean,
    ): Boolean {
        if (externalIdsConflict(accIds, candidateIds)) return false
        if (SmbFilenameParser.parseSeasonFolderNumber(candidateTitle) != null) return false
        if (externalIdsMatch(accIds, candidateIds)) return true
        // Allow absorbed merged movies/series (different parsedTitle resolved to the same TMDB ID)
        // to reuse cached TMDB metadata on incremental scans, while rejecting stale season-titled
        // entries above (e.g. "1° Serie" / "1' Season").
        if (candidateIds.tmdb != null || !candidateIds.imdb.isNullOrBlank() || candidateIds.tvdb != null) {
            return true
        }
        val accKey = if (isSeries) {
            SmbFilenameParser.normalizeSeriesTitleKey(accTitle)
        } else {
            SmbFilenameParser.normalizeTitleKey(accTitle)
        }
        val candidateKey = if (isSeries) {
            SmbFilenameParser.normalizeSeriesTitleKey(candidateTitle)
        } else {
            SmbFilenameParser.normalizeTitleKey(candidateTitle)
        }
        return accKey.isNotEmpty() && accKey == candidateKey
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

    private fun ParsedNfoMetadata.slimForCache(): ParsedNfoMetadata = ParsedNfoMetadata(
        title = title,
        originalTitle = originalTitle,
        year = year,
        releaseDate = releaseDate,
        externalIds = externalIds,
        season = season,
        episode = episode,
    )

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

    private data class EnrichTask(
        val isMovie: Boolean,
        val index: Int,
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
        val merged = ArrayList<SeriesAccumulator>(buckets.size)
        val seasonsByIdx = ArrayList<MutableSet<Int>>(buckets.size)
        val byTmdb = HashMap<Long, MutableList<Int>>()
        val byTvdb = HashMap<Long, MutableList<Int>>()
        val byImdb = HashMap<String, MutableList<Int>>()
        val byTitle = HashMap<String, MutableList<Int>>()

        fun indexBucket(idx: Int, acc: SeriesAccumulator) {
            acc.externalIds.tmdb?.let { id ->
                val list = byTmdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            acc.externalIds.tvdb?.let { id ->
                val list = byTvdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            acc.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                val list = byImdb.getOrPut(id) { mutableListOf() }
                if (idx !in list) list += idx
            }
            val normTitle = SmbFilenameParser.normalizeSeriesTitleKey(acc.nfo?.title ?: acc.parsedTitle)
            if (normTitle.isNotEmpty()) {
                val list = byTitle.getOrPut(normTitle) { mutableListOf() }
                if (idx !in list) list += idx
            }
        }

        for (incoming in buckets) {
            val incSeasons = incoming.episodes.keys.mapTo(mutableSetOf()) { it.first }
            val incTitle = incoming.nfo?.title ?: incoming.parsedTitle
            val incYear = incoming.nfo?.year ?: incoming.parsedYear
            val incNormTitle = SmbFilenameParser.normalizeSeriesTitleKey(incTitle)

            var matchIdx = Int.MAX_VALUE
            fun consider(candidates: List<Int>?) {
                if (candidates == null) return
                for (idx in candidates) {
                    if (idx >= matchIdx) continue
                    val target = merged[idx]
                    if (smbSeriesCanMerge(
                            aIds = target.externalIds,
                            aTitle = target.nfo?.title ?: target.parsedTitle,
                            aYear = target.nfo?.year ?: target.parsedYear,
                            aSeasons = seasonsByIdx[idx],
                            bIds = incoming.externalIds,
                            bTitle = incTitle,
                            bYear = incYear,
                            bSeasons = incSeasons,
                        )
                    ) {
                        matchIdx = idx
                    }
                }
            }
            incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
            incoming.externalIds.tvdb?.let { consider(byTvdb[it]) }
            incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }
            if (incNormTitle.isNotEmpty()) consider(byTitle[incNormTitle])

            if (matchIdx == Int.MAX_VALUE) {
                val newIdx = merged.size
                merged += incoming
                seasonsByIdx += incSeasons
                indexBucket(newIdx, incoming)
            } else {
                val existing = merged[matchIdx]
                existing.parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull()
                existing.externalIds = existing.externalIds.mergeMissing(incoming.externalIds)
                if (existing.nfo == null && incoming.nfo != null) existing.nfo = incoming.nfo
                existing.art = existing.art.mergeMissing(incoming.art)
                seasonsByIdx[matchIdx].addAll(incSeasons)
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
                indexBucket(matchIdx, existing)
            }
        }
        return merged
    }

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
        private const val WALK_CONCURRENCY = 2
        private const val ENRICH_WORKER_COUNT = 6
        private const val MAX_NFO_CACHE_ENTRIES = 5_000
        internal const val TMDB_NEGATIVE_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        private val POSTER_STEMS = setOf("poster", "folder", "cover", "movie")
        private val BACKDROP_STEMS = setOf("fanart", "backdrop", "background")
        private val LOGO_STEMS = setOf("clearlogo", "logo")

        internal val MEDIA_FILE_ORDER = compareByDescending<SmbMediaFile> { resolutionRank(it.resolution) }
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

        internal fun mergeEnrichedSeries(series: List<SmbIndexedSeries>): List<SmbIndexedSeries> {
            if (series.size <= 1) return series
            val merged = ArrayList<SmbIndexedSeries>(series.size)
            val seasonsByIdx = ArrayList<MutableSet<Int>>(series.size)
            val titlesByIdx = ArrayList<List<String>>(series.size)
            val byTmdb = HashMap<Long, MutableList<Int>>()
            val byTvdb = HashMap<Long, MutableList<Int>>()
            val byImdb = HashMap<String, MutableList<Int>>()
            val byTitle = HashMap<String, MutableList<Int>>()

            fun seriesTitles(item: SmbIndexedSeries): List<String> =
                listOfNotNull(item.displayTitle, item.parsedTitle, item.metadata.originalTitle).distinct()

            fun indexSeries(idx: Int, item: SmbIndexedSeries, titles: List<String>) {
                item.externalIds.tmdb?.let { id ->
                    val list = byTmdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                item.externalIds.tvdb?.let { id ->
                    val list = byTvdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                item.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                    val list = byImdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                for (t in titles) {
                    val norm = SmbFilenameParser.normalizeSeriesTitleKey(t)
                    if (norm.isNotEmpty()) {
                        val list = byTitle.getOrPut(norm) { mutableListOf() }
                        if (idx !in list) list += idx
                    }
                }
            }

            for (incoming in series) {
                val incSeasons = incoming.episodes.mapTo(mutableSetOf()) { it.season }
                val incomingTitles = seriesTitles(incoming)

                var matchIndex = Int.MAX_VALUE
                fun consider(candidates: List<Int>?) {
                    if (candidates == null) return
                    for (idx in candidates) {
                        if (idx >= matchIndex) continue
                        val existing = merged[idx]
                        val exSeasons = seasonsByIdx[idx]
                        val existingTitles = titlesByIdx[idx]
                        val canMerge = existingTitles.any { exTitle ->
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
                        if (canMerge) {
                            matchIndex = idx
                        }
                    }
                }

                incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
                incoming.externalIds.tvdb?.let { consider(byTvdb[it]) }
                incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }
                for (t in incomingTitles) {
                    val norm = SmbFilenameParser.normalizeSeriesTitleKey(t)
                    if (norm.isNotEmpty()) consider(byTitle[norm])
                }

                if (matchIndex == Int.MAX_VALUE) {
                    val newIdx = merged.size
                    merged += incoming
                    seasonsByIdx += incSeasons
                    titlesByIdx += incomingTitles
                    indexSeries(newIdx, incoming, incomingTitles)
                } else {
                    val combined = combineIndexedSeries(merged[matchIndex], incoming)
                    val combinedTitles = seriesTitles(combined)
                    merged[matchIndex] = combined
                    seasonsByIdx[matchIndex].addAll(incSeasons)
                    titlesByIdx[matchIndex] = combinedTitles
                    indexSeries(matchIndex, combined, combinedTitles)
                }
            }
            return merged
        }

        internal fun combineIndexedSeries(first: SmbIndexedSeries, second: SmbIndexedSeries): SmbIndexedSeries {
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

        internal fun mergeEnrichedMovies(movies: List<SmbIndexedMovie>): List<SmbIndexedMovie> {
            if (movies.size <= 1) return movies
            val merged = ArrayList<SmbIndexedMovie>(movies.size)
            val byTmdb = HashMap<Long, MutableList<Int>>()
            val byImdb = HashMap<String, MutableList<Int>>()

            fun indexMovie(idx: Int, movie: SmbIndexedMovie) {
                movie.externalIds.tmdb?.let { id ->
                    val list = byTmdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
                movie.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { id ->
                    val list = byImdb.getOrPut(id) { mutableListOf() }
                    if (idx !in list) list += idx
                }
            }

            for (incoming in movies) {
                var matchIndex = Int.MAX_VALUE
                fun consider(candidates: List<Int>?) {
                    if (candidates == null) return
                    for (idx in candidates) {
                        if (idx >= matchIndex) continue
                        val existing = merged[idx]
                        val conflict = (existing.externalIds.tmdb != null && incoming.externalIds.tmdb != null && existing.externalIds.tmdb != incoming.externalIds.tmdb) ||
                            (existing.externalIds.imdb != null && incoming.externalIds.imdb != null && !existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                        if (!conflict && (
                                (existing.externalIds.tmdb != null && existing.externalIds.tmdb == incoming.externalIds.tmdb) ||
                                    (existing.externalIds.imdb != null && existing.externalIds.imdb.equals(incoming.externalIds.imdb, ignoreCase = true))
                                )
                        ) {
                            matchIndex = idx
                        }
                    }
                }
                incoming.externalIds.tmdb?.let { consider(byTmdb[it]) }
                incoming.externalIds.imdb?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { consider(byImdb[it]) }

                if (matchIndex == Int.MAX_VALUE) {
                    val newIdx = merged.size
                    merged += incoming
                    indexMovie(newIdx, incoming)
                } else {
                    val existing = merged[matchIndex]
                    val preferIncoming = !existing.metadata.tmdbEnriched && incoming.metadata.tmdbEnriched
                    val primary = if (preferIncoming) incoming else existing
                    val secondary = if (preferIncoming) existing else incoming
                    val combinedFiles = (existing.files + incoming.files)
                        .distinctBy { normalizeSmbRelativePath(it.relativePath).lowercase() }
                        .sortedWith(MEDIA_FILE_ORDER)
                    val combined = primary.copy(
                        id = existing.id,
                        parsedYear = listOfNotNull(existing.parsedYear, incoming.parsedYear).minOrNull(),
                        externalIds = primary.externalIds.mergeMissing(secondary.externalIds),
                        metadata = primary.metadata.mergeMissingMetadata(secondary.metadata),
                        files = combinedFiles,
                        localPosterPath = primary.localPosterPath ?: secondary.localPosterPath,
                        localBackdropPath = primary.localBackdropPath ?: secondary.localBackdropPath,
                        localLogoPath = primary.localLogoPath ?: secondary.localLogoPath,
                    )
                    merged[matchIndex] = combined
                    indexMovie(matchIndex, combined)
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
            tmdbLastAttemptEpochMs = if (tmdbEnriched || other.tmdbEnriched) null else (tmdbLastAttemptEpochMs ?: other.tmdbLastAttemptEpochMs),
        )
    }
}
