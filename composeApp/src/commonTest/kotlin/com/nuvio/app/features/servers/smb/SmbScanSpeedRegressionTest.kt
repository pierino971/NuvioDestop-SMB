package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.catalog.CatalogPage
import com.nuvio.app.features.home.HomeRepository
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerCapability
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerItemDetails
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPage
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackSession
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerSignIn
import com.nuvio.app.features.servers.ServerTitle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SmbScanSpeedRegressionTest {

    private val installedConnectionIds = mutableListOf<String>()
    private val defaultHomeAddonFetcher = HomeRepository.fetchAddonCatalogPage

    @AfterTest
    fun tearDown() {
        HomeRepository.fetchAddonCatalogPage = defaultHomeAddonFetcher
        HomeRepository.clear()
        installedConnectionIds.forEach { ServerRepository.remove(it) }
        installedConnectionIds.clear()
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID || it.id == "fake-versioned-server" }
        if (SmbPlatformBackend.isSupported) {
            ServerProviders.registered += SmbProvider.shared
        }
    }

    private class InMemorySmbTransport(
        val files: LinkedHashMap<String, Entry>,
    ) : SmbTransport {
        data class Entry(
            val size: Long = 2_000_000_000L,
            val mtime: Long = 1_700_000_000_000L,
            val text: String? = null,
        )

        var listCalls = 0

        override val isSupported: Boolean = true

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck(serverName = location.defaultDisplayName)

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> {
            listCalls++
            val normDir = normalizeSmbRelativePath(relativePath)
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
            val dirs = linkedSetOf<String>()
            val entries = mutableListOf<SmbFileEntry>()
            for ((path, entry) in files) {
                val norm = normalizeSmbRelativePath(path)
                if (!norm.startsWith(prefix)) continue
                val remainder = norm.removePrefix(prefix)
                val slash = remainder.indexOf('/')
                if (slash >= 0) {
                    val dirName = remainder.substring(0, slash)
                    if (dirs.add(dirName)) {
                        entries += SmbFileEntry(
                            relativePath = if (prefix.isEmpty()) dirName else "$prefix$dirName",
                            name = dirName,
                            isDirectory = true,
                            sizeBytes = 0L,
                            lastModifiedEpochMs = 0L,
                        )
                    }
                } else {
                    entries += SmbFileEntry(
                        relativePath = norm,
                        name = remainder,
                        isDirectory = false,
                        sizeBytes = entry.size,
                        lastModifiedEpochMs = entry.mtime,
                    )
                }
            }
            return entries
        }

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int,
        ): String? = files[normalizeSmbRelativePath(relativePath)]?.text

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = SmbStreamHandle(token = "t", url = "http://127.0.0.1:41234/smb/t/$fileName")

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    @Test
    fun `zero-change reindex hits fast path with zero disk writes and zero notifyIndexUpdated calls`() = runTest {
        val files = linkedMapOf(
            "Movies/Matrix (1999)/The.Matrix.1999.1080p.mkv" to InMemorySmbTransport.Entry(size = 8_000_000_000L),
            "TV/Severance/Season 01/Severance.S01E01.mkv" to InMemorySmbTransport.Entry(size = 2_000_000_000L),
        )
        val transport = InMemorySmbTransport(files)
        val storage = mutableMapOf<String, String>()
        var diskWriteCount = 0
        var savedSyncCount = 0
        var tmdbCalls = 0

        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbCalls++
                when {
                    "search/movie" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-30","popularity":99.0}]}""",
                    )
                    "movie/603" in url -> SmbHttpResponse(
                        200,
                        """{"id":603,"title":"The Matrix","release_date":"1999-03-30","imdb_id":"tt0133093"}""",
                    )
                    "search/tv" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":95396,"name":"Severance","first_air_date":"2022-02-18","popularity":90.0}]}""",
                    )
                    "tv/95396" in url -> SmbHttpResponse(
                        200,
                        """{"id":95396,"name":"Severance","first_air_date":"2022-02-18","external_ids":{"imdb_id":"tt11280740"}}""",
                    )
                    else -> SmbHttpResponse(404, "")
                }
            },
            delayFn = {},
        )
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v ->
                diskWriteCount++
                if (v == null) storage.remove(k) else storage[k] = v
            },
            indexStorageClear = storage::clear,
            syncSavedItems = { _, _ -> savedSyncCount++ },
            removeSavedItems = {},
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("TV", "TV", ServerMediaKind.SERIES, selected = true),
                ),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += conn.id

        // Initial scan across 2 libraries must persist strictly ONCE (no mid-scan onScanComplete disk/Saved storms!).
        val revBeforeInitial = ServerRepository.uiState.value.revision
        val initialSummary = provider.reindex(conn.id)
        assertEquals(1, initialSummary.movieCount)
        assertEquals(1, initialSummary.seriesCount)
        assertEquals(1, diskWriteCount, "Initial 2-library scan must persist to disk strictly once")
        assertEquals(1, savedSyncCount, "Initial 2-library scan must sync Saved strictly once")
        assertEquals(
            revBeforeInitial + 1,
            ServerRepository.uiState.value.revision,
            "Initial 2-library scan must emit notifyIndexUpdated strictly once (no mid-scan or double-notify)",
        )
        assertTrue(tmdbCalls > 0)

        // Routine 0-change reindex(): must walk SMB, hit fast path, perform 0 disk writes, 0 Saved syncs,
        // 0 TMDB calls, and 0 notifyIndexUpdated() revision bumps!
        val listCallsBefore = transport.listCalls
        val tmdbCallsBefore = tmdbCalls
        val revBeforeZeroChange = ServerRepository.uiState.value.revision
        val secondSummary = provider.reindex(conn.id)
        assertEquals(1, secondSummary.movieCount)
        assertEquals(1, secondSummary.seriesCount)
        assertTrue(transport.listCalls > listCallsBefore, "reindex() must still walk SMB to detect new files")
        assertEquals(1, diskWriteCount, "0-change reindex must perform 0 additional disk writes")
        assertEquals(1, savedSyncCount, "0-change reindex must perform 0 additional Saved syncs")
        assertEquals(tmdbCallsBefore, tmdbCalls, "0-change reindex must perform 0 additional TMDB calls")
        assertEquals(
            revBeforeZeroChange,
            ServerRepository.uiState.value.revision,
            "0-change reindex must perform 0 notifyIndexUpdated() calls",
        )

        // refreshLibraries() with identical libraries must NOT bump ServerRepository revision either.
        ServerRepository.refreshLibraries(conn.id)
        assertEquals(
            revBeforeZeroChange,
            ServerRepository.uiState.value.revision,
            "No-op refreshLibraries() must not bump revision",
        )
    }

    @Test
    fun `absorbed merged movie and series reuse TMDB cache via normalized relativePath on incremental scan`() = runTest {
        val files = linkedMapOf(
            // Two movies with different parsed titles/IDs that resolve to the SAME TMDB movie (603) and merge!
            "Movies/The.Matrix.1999.1080p.mkv" to InMemorySmbTransport.Entry(size = 8_000_000_000L),
            "Movies/Matrix.Reloaded.Cut.1999.2160p.mkv" to InMemorySmbTransport.Entry(size = 20_000_000_000L),
            // Two series folders with different parsed titles that resolve to the SAME TMDB show (1396) and merge!
            "TV/Breaking.Bad/Season 01/Breaking.Bad.S01E01.mkv" to InMemorySmbTransport.Entry(size = 2_000_000_000L),
            "TV/Heisenberg.Chronicles/Season 02/Heisenberg.Chronicles.S02E01.mkv" to InMemorySmbTransport.Entry(size = 2_000_000_000L),
        )
        val transport = InMemorySmbTransport(files)
        val tmdbRequests = mutableListOf<String>()
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbRequests += url
                when {
                    "search/movie" in url && "Inception" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":27205,"title":"Inception","release_date":"2010-07-16","popularity":95.0}]}""",
                    )
                    "movie/27205" in url -> SmbHttpResponse(
                        200,
                        """{"id":27205,"title":"Inception","release_date":"2010-07-16","imdb_id":"tt1375666"}""",
                    )
                    "search/movie" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":603,"title":"The Matrix","original_title":"Matrix Reloaded Cut","release_date":"1999-03-30","popularity":99.0}]}""",
                    )
                    "movie/603" in url -> SmbHttpResponse(
                        200,
                        """{"id":603,"title":"The Matrix","release_date":"1999-03-30","imdb_id":"tt0133093"}""",
                    )
                    "search/tv" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":1396,"name":"Breaking Bad","original_name":"Heisenberg Chronicles","first_air_date":"2008-01-20","popularity":99.0}]}""",
                    )
                    "tv/1396" in url -> SmbHttpResponse(
                        200,
                        """{"id":1396,"name":"Breaking Bad","first_air_date":"2008-01-20","external_ids":{"imdb_id":"tt0903747","tvdb_id":81189}}""",
                    )
                    else -> SmbHttpResponse(404, "")
                }
            },
            delayFn = {},
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { 50_000L })
        val location = SmbLocation(host = "nas.local", share = "Media")
        val creds = SmbCredentials(guest = true)
        val mixedLib = ServerLibrary(id = "", name = "Media", kind = ServerMediaKind.MIXED, selected = true)

        val first = indexer.indexLibrary("c1", location, creds, mixedLib, previous = null)
        // Both movies merged into 1 (with 2 files), both series merged into 1 (with S01E01 + S02E01)
        assertEquals(1, first.movies.size)
        assertEquals(2, first.movies.single().files.size)
        assertEquals(1, first.series.size)
        assertEquals(2, first.series.single().episodes.size)

        // Add an unrelated new movie so fingerprint fast-path does NOT run.
        // The absorbed movie & absorbed series buckets MUST reuse TMDB cache via relativePath with 0 TMDB queries!
        files["Movies/Inception.2010.1080p.mkv"] = InMemorySmbTransport.Entry(size = 9_000_000_000L)
        val reqCountBefore = tmdbRequests.size
        val second = indexer.indexLibrary("c1", location, creds, mixedLib, previous = first)

        val newRequests = tmdbRequests.drop(reqCountBefore)
        assertEquals(2, second.movies.size)
        assertEquals(1, second.series.size)
        assertTrue(newRequests.any { "Inception" in it }, "Only the newly added Inception should query TMDB")
        assertTrue(
            newRequests.none { "Matrix" in it || "movie/603" in it },
            "Absorbed merged movie must NOT re-query TMDB: $newRequests",
        )
        assertTrue(
            newRequests.none { "Heisenberg" in it || "Breaking" in it || "tv/1396" in it },
            "Absorbed merged series must NOT re-query TMDB: $newRequests",
        )
    }

    @Test
    fun `v1 and v2 SmbConnectionIndex migrate in place to v3 preserving tmdbEnriched externalIds and fileFingerprints`() = runTest {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        for (legacyVersion in listOf(1, 2)) {
            val fingerprints = mapOf(
                "Movies/Matrix.1080p.mkv" to SmbFileFingerprint(5_000_000_000L, 1000L),
                "Movies/Matrix.4K.mkv" to SmbFileFingerprint(25_000_000_000L, 2000L),
                "TV/Show/S01E01.mkv" to SmbFileFingerprint(1_000_000_000L, 3000L),
                "TV/Show/S02E01.mkv" to SmbFileFingerprint(1_100_000_000L, 4000L),
            )
            val legacyIndex = SmbConnectionIndex(
                version = legacyVersion,
                indexedAtEpochMs = 123_456L,
                libraries = mapOf(
                    "" to SmbIndexedLibrary(
                        libraryId = "",
                        name = "Media",
                        kind = ServerMediaKind.MIXED,
                        movies = listOf(
                            SmbIndexedMovie(
                                id = "m-1",
                                libraryId = "",
                                parsedTitle = "The Matrix",
                                parsedYear = 1999,
                                externalIds = SmbExternalIds(imdb = "tt0133093", tmdb = 603L),
                                metadata = SmbRichMetadata(title = "The Matrix", tmdbEnriched = true, posterUrl = "https://img/m.jpg"),
                                files = listOf(SmbMediaFile("Movies/Matrix.1080p.mkv", "Matrix.1080p.mkv", 5_000_000_000L, 1000L, "MKV", resolution = "1080p")),
                            ),
                            SmbIndexedMovie(
                                id = "m-2",
                                libraryId = "",
                                parsedTitle = "Matrix 4K",
                                parsedYear = 1999,
                                externalIds = SmbExternalIds(tmdb = 603L),
                                metadata = SmbRichMetadata(title = "The Matrix", tmdbEnriched = true),
                                files = listOf(SmbMediaFile("Movies/Matrix.4K.mkv", "Matrix.4K.mkv", 25_000_000_000L, 2000L, "MKV", resolution = "4K")),
                            ),
                        ),
                        series = listOf(
                            SmbIndexedSeries(
                                id = "s-1",
                                libraryId = "",
                                parsedTitle = "Breaking Bad",
                                externalIds = SmbExternalIds(tmdb = 1396L, imdb = "tt0903747", tvdb = 81189L),
                                metadata = SmbRichMetadata(title = "Breaking Bad", tmdbEnriched = true),
                                episodes = listOf(SmbIndexedEpisode("s-1:s1e1", "s-1", 1, 1)),
                                enrichedSeasons = setOf(1),
                            ),
                            SmbIndexedSeries(
                                id = "s-2",
                                libraryId = "",
                                parsedTitle = "Breaking Bad",
                                externalIds = SmbExternalIds(tmdb = 1396L),
                                metadata = SmbRichMetadata(title = "Breaking Bad", tmdbEnriched = true),
                                episodes = listOf(SmbIndexedEpisode("s-2:s2e1", "s-2", 2, 1)),
                                enrichedSeasons = setOf(2),
                            ),
                        ),
                        fileFingerprints = fingerprints,
                        indexedAtEpochMs = 123_456L,
                    ),
                ),
            )
            val storage = mutableMapOf("c-legacy-$legacyVersion" to json.encodeToString(SmbConnectionIndex.serializer(), legacyIndex))
            val provider = SmbProvider(
                transport = InMemorySmbTransport(linkedMapOf()),
                enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
                indexStorageRead = storage::get,
                indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
                indexStorageClear = storage::clear,
            )

            val loaded = assertNotNull(provider.cachedIndexOrLoad("c-legacy-$legacyVersion"))
            assertEquals(SMB_INDEX_VERSION, loaded.version, "v$legacyVersion index must migrate to v$SMB_INDEX_VERSION")
            val lib = assertNotNull(loaded.libraries[""])
            assertEquals(fingerprints, lib.fileFingerprints, "fileFingerprints must be preserved")
            // Duplicate movies & series merged in place!
            assertEquals(1, lib.movies.size)
            val movie = lib.movies.single()
            assertTrue(movie.metadata.tmdbEnriched)
            assertEquals(603L, movie.externalIds.tmdb)
            assertEquals("tt0133093", movie.externalIds.imdb)
            assertEquals(2, movie.files.size)

            assertEquals(1, lib.series.size)
            val show = lib.series.single()
            assertTrue(show.metadata.tmdbEnriched)
            assertEquals(1396L, show.externalIds.tmdb)
            assertEquals("tt0903747", show.externalIds.imdb)
            assertEquals(81189L, show.externalIds.tvdb)
            assertEquals(2, show.episodes.size)
            assertEquals(setOf(1, 2), show.enrichedSeasons)

            // Persisted storage should now be bumped to v3
            val persisted = json.decodeFromString(SmbConnectionIndex.serializer(), storage["c-legacy-$legacyVersion"]!!)
            assertEquals(SMB_INDEX_VERSION, persisted.version)
        }
    }

    @Test
    fun `HomeRepository reuses unchanged cached addon sections when server catalogVersion changes`() = runTest {
        var serverVersion = 100L
        var serverTitleLabel = "Server Movie v1"
        val fakeServerProvider = object : ServerProvider {
            override val id: String = "fake-versioned-server"
            override val displayName: String = "FakeServer"
            override val capabilities: Set<ServerCapability> = emptySet()
            override val minimumVersion: String = "1.0"
            override fun catalogVersion(connectionId: String): Long = serverVersion
            override suspend fun signIn(address: String, username: String, password: String): ServerSignIn =
                ServerSignIn(address, "Fake NAS", "srv-1", "u1", "User", "tok")
            override suspend fun libraries(session: ServerSession): List<ServerLibrary> = listOf(
                ServerLibrary(id = "movies", name = "NAS Movies", kind = ServerMediaKind.MOVIE, selected = true),
            )
            override suspend fun libraryPage(
                session: ServerSession,
                library: ServerLibrary,
                start: Int,
                limit: Int,
            ): ServerPage<ServerTitle> = ServerPage(
                items = listOf(
                    ServerTitle(
                        preview = MetaPreview(id = "srv-m1", type = "movie", name = serverTitleLabel),
                    ),
                ),
                totalCount = 1,
            )
            override suspend fun details(session: ServerSession, itemId: String): ServerItemDetails = error("unused")
            override suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate> = emptyList()
            override suspend fun preparePlayback(
                session: ServerSession,
                request: ServerPlaybackRequest,
            ): ServerPlaybackSession = error("unused")
        }

        ServerProviders.registered.removeAll { it.id == fakeServerProvider.id }
        ServerProviders.registered += fakeServerProvider
        val conn = ServerRepository.connect(fakeServerProvider, "http://fake.local", "u", "p")
        installedConnectionIds += conn.id

        val addon = ManagedAddon(
            manifestUrl = "https://addon.test/manifest.json",
            manifest = AddonManifest(
                id = "test.addon",
                name = "Test Addon",
                description = "",
                version = "1.0.0",
                resources = listOf(AddonResource(name = "catalog", types = listOf("movie"))),
                types = listOf("movie"),
                catalogs = listOf(AddonCatalog(type = "movie", id = "popular", name = "Popular")),
                transportUrl = "https://addon.test/manifest.json",
            ),
        )

        var addonFetchCalls = 0
        HomeRepository.clear()
        HomeRepository.fetchAddonCatalogPage = { _, _, _, _, _, _ ->
            addonFetchCalls++
            CatalogPage(
                items = listOf(MetaPreview(id = "tt0133093", type = "movie", name = "The Matrix")),
                rawItemCount = 1,
                nextSkip = null,
            )
        }

        // First load fetches both addon and server catalog
        HomeRepository.refreshForTest(listOf(addon), force = false)
        assertEquals(1, addonFetchCalls)
        assertFalse(HomeRepository.uiState.value.isLoading)
        assertEquals(2, HomeRepository.uiState.value.sections.size)
        assertTrue(HomeRepository.uiState.value.sections.any { it.items.any { item -> item.name == "Server Movie v1" } })

        // Server catalogVersion changes (e.g. SMB index updated): HomeRepository MUST reuse the cached addon section
        // and ONLY re-fetch the changed server catalog!
        serverVersion = 200L
        serverTitleLabel = "Server Movie v2"
        HomeRepository.refreshForTest(listOf(addon), force = false)
        assertEquals(1, addonFetchCalls, "Unchanged addon catalog must be reused from cachedSections without HTTP refetch")
        assertFalse(HomeRepository.uiState.value.isLoading)
        assertEquals(2, HomeRepository.uiState.value.sections.size)
        assertTrue(HomeRepository.uiState.value.sections.any { it.items.any { item -> item.name == "Server Movie v2" } })
        assertTrue(HomeRepository.uiState.value.sections.any { it.items.any { item -> item.name == "The Matrix" } })

        // Removing the server connection leaves only the cached addon catalog:
        // requestsToFetch is empty -> 0 HTTP calls, still publishes isLoading = false!
        ServerRepository.remove(conn.id)
        installedConnectionIds.remove(conn.id)
        HomeRepository.refreshForTest(listOf(addon), force = false)
        assertEquals(1, addonFetchCalls, "All-cached refresh must perform 0 HTTP fetches")
        assertFalse(HomeRepository.uiState.value.isLoading)
        assertEquals(1, HomeRepository.uiState.value.sections.size)

        // Explicit force = true MUST refetch the addon catalog
        HomeRepository.refreshForTest(listOf(addon), force = true)
        assertEquals(2, addonFetchCalls, "force = true must refetch addon catalog")
        assertFalse(HomeRepository.uiState.value.isLoading)
    }

    @Test
    fun `SmbMetadataEnricher uses 0ms default pacer, 500ms 5xx retry, and shared 429 backoff`() = runTest {
        assertEquals(0L, SmbMetadataEnricher.DEFAULT_MIN_REQUEST_INTERVAL_MS)

        // 5xx retries once with 500ms delay then returns TransientFailure
        val fiveXxDelays = mutableListOf<Long>()
        val fiveXxEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { SmbHttpResponse(status = 502, body = "Bad Gateway") },
            delayFn = { fiveXxDelays += it },
        )
        assertEquals(
            SmbEnrichAttempt.TransientFailure,
            fiveXxEnricher.enrichMovieAttempt("Movie", 2020, SmbExternalIds(), SmbRichMetadata()),
        )
        assertEquals(listOf(500L), fiveXxDelays)

        // 429 Retry-After > 5s is capped at 5_000ms and stops after max 2 retries
        val rateLimitDelays = mutableListOf<Long>()
        val rateLimitedEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { SmbHttpResponse(status = 429, body = "", headers = mapOf("Retry-After" to "30")) },
            delayFn = { rateLimitDelays += it },
        )
        assertEquals(
            SmbEnrichAttempt.TransientFailure,
            rateLimitedEnricher.enrichMovieAttempt("Movie", 2020, SmbExternalIds(), SmbRichMetadata()),
        )
        assertEquals(listOf(5_000L, 5_000L), rateLimitDelays)

        // Concurrent healthy requests incur zero pacer delays
        val healthyDelays = mutableListOf<Long>()
        val healthyEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                when {
                    "search/movie" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-30","popularity":99.0}]}""",
                    )
                    "movie/603" in url -> SmbHttpResponse(
                        200,
                        """{"id":603,"title":"The Matrix","release_date":"1999-03-30","imdb_id":"tt0133093"}""",
                    )
                    else -> SmbHttpResponse(404, "")
                }
            },
            delayFn = { healthyDelays += it },
        )
        val results = (1..6).map {
            async { healthyEnricher.enrichMovieAttempt("The Matrix", 1999, SmbExternalIds(), SmbRichMetadata()) }
        }.awaitAll()
        assertTrue(results.all { it is SmbEnrichAttempt.Enriched })
        assertTrue(healthyDelays.isEmpty(), "Healthy requests must not incur pacer delays: $healthyDelays")
    }

    @Test
    fun `HomeRepository duplicate in-flight refresh does not cancel active fetch or wedge isLoading`() = runTest {
        val addon = ManagedAddon(
            manifestUrl = "https://addon.dup.test/manifest.json",
            manifest = AddonManifest(
                id = "test.dup.addon",
                name = "Dup Addon",
                description = "",
                version = "1.0.0",
                resources = listOf(AddonResource(name = "catalog", types = listOf("movie"))),
                types = listOf("movie"),
                catalogs = listOf(AddonCatalog(type = "movie", id = "popular", name = "Popular")),
                transportUrl = "https://addon.dup.test/manifest.json",
            ),
        )
        val fetchStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        var fetchCount = 0
        HomeRepository.clear()
        HomeRepository.fetchAddonCatalogPage = { _, _, _, _, _, _ ->
            fetchCount++
            fetchStarted.complete(Unit)
            allowFinish.await()
            CatalogPage(
                items = listOf(MetaPreview(id = "tt0133093", type = "movie", name = "The Matrix")),
                rawItemCount = 1,
                nextSkip = null,
            )
        }

        // Start first refresh asynchronously via public refresh()
        HomeRepository.refresh(listOf(addon), force = false)
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { fetchStarted.await() }
        }
        assertTrue(HomeRepository.uiState.value.isLoading)

        // Second identical refresh while first is in-flight MUST NOT cancel activeJob or wedge isLoading!
        HomeRepository.refresh(listOf(addon), force = false)
        allowFinish.complete(Unit)

        withContext(Dispatchers.Default) {
            withTimeout(5_000L) {
                HomeRepository.uiState.first { !it.isLoading && it.sections.isNotEmpty() }
            }
        }
        assertFalse(HomeRepository.uiState.value.isLoading)
        assertEquals(1, fetchCount)
        assertEquals(1, HomeRepository.uiState.value.sections.size)
    }

    @Test
    fun `SmbIndexer relativePath fallback does not reuse cached TMDB metadata when NFO specifies conflicting external ID`() = runTest {
        val files = linkedMapOf(
            "Movies/Avatar/Avatar.mkv" to InMemorySmbTransport.Entry(size = 8_000_000_000L, mtime = 1000L),
        )
        val transport = InMemorySmbTransport(files)
        val tmdbRequests = mutableListOf<String>()
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbRequests += url
                when {
                    "search/movie" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":19995,"title":"Avatar","release_date":"2009-12-15","popularity":99.0}]}""",
                    )
                    "movie/19995" in url -> SmbHttpResponse(
                        200,
                        """{"id":19995,"title":"Avatar (2009)","release_date":"2009-12-15","imdb_id":"tt0499549"}""",
                    )
                    "movie/76600" in url -> SmbHttpResponse(
                        200,
                        """{"id":76600,"title":"Avatar: The Way of Water","release_date":"2022-12-14","imdb_id":"tt1630029"}""",
                    )
                    else -> SmbHttpResponse(404, "")
                }
            },
            delayFn = {},
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { 50_000L })
        val location = SmbLocation(host = "nas.local", share = "Media")
        val creds = SmbCredentials(guest = true)
        val movieLib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true)

        val first = indexer.indexLibrary("c1", location, creds, movieLib, previous = null)
        assertEquals(19995L, first.movies.single().externalIds.tmdb)
        assertEquals("Avatar (2009)", first.movies.single().displayTitle)

        // User adds an NFO correcting the TMDB ID to 76600: relativePath fallback MUST NOT copy old 19995 metadata!
        val nfo = """<movie><title>Avatar: The Way of Water</title><uniqueid type="tmdb">76600</uniqueid></movie>"""
        files["Movies/Avatar/Avatar.nfo"] = InMemorySmbTransport.Entry(size = nfo.length.toLong(), mtime = 2000L, text = nfo)

        val second = indexer.indexLibrary("c1", location, creds, movieLib, previous = first)
        val updated = second.movies.single()
        assertEquals(76600L, updated.externalIds.tmdb)
        assertEquals("Avatar: The Way of Water", updated.displayTitle)
        assertTrue(tmdbRequests.any { "movie/76600" in it }, "Conflicting NFO TMDB ID must trigger fresh TMDB enrichment")
    }

    @Test
    fun `SmbMetadataEnricher concurrent 429 shared backoff pauses peer workers until deadline`() = runTest {
        var now = 10_000L
        val worker1Hit429 = CompletableDeferred<Unit>()
        val worker2Paused = CompletableDeferred<Unit>()
        val releaseWorker1 = CompletableDeferred<Unit>()
        val delays = mutableListOf<Long>()
        var calls = 0

        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                calls++
                when {
                    "MovieA" in url && calls == 1 -> SmbHttpResponse(
                        status = 429,
                        body = "",
                        headers = mapOf("Retry-After" to "2"),
                    )
                    "search/movie" in url && "MovieA" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":1,"title":"MovieA","release_date":"2020-01-01","popularity":50.0}]}""",
                    )
                    "movie/1" in url -> SmbHttpResponse(200, """{"id":1,"title":"MovieA"}""")
                    "search/movie" in url && "MovieB" in url -> SmbHttpResponse(
                        200,
                        """{"results":[{"id":2,"title":"MovieB","release_date":"2020-01-01","popularity":50.0}]}""",
                    )
                    "movie/2" in url -> SmbHttpResponse(200, """{"id":2,"title":"MovieB"}""")
                    else -> SmbHttpResponse(404, "")
                }
            },
            delayFn = { ms ->
                delays += ms
                if (!worker1Hit429.isCompleted) {
                    worker1Hit429.complete(Unit)
                    releaseWorker1.await()
                } else {
                    worker2Paused.complete(Unit)
                    releaseWorker1.await()
                }
            },
            nowMs = { now },
        )

        val job1 = async { enricher.enrichMovieAttempt("MovieA", 2020, SmbExternalIds(), SmbRichMetadata()) }
        worker1Hit429.await()

        // Worker 2 starts while Worker 1's shared 429 backoffUntilMs is active -> Worker 2 must observe the 2000ms wait!
        val job2 = async { enricher.enrichMovieAttempt("MovieB", 2020, SmbExternalIds(), SmbRichMetadata()) }
        worker2Paused.await()
        now += 2_000L
        releaseWorker1.complete(Unit)

        assertTrue(job1.await() is SmbEnrichAttempt.Enriched)
        assertTrue(job2.await() is SmbEnrichAttempt.Enriched)
        assertEquals(listOf(2_000L, 2_000L), delays, "Both Worker 1 (429) and peer Worker 2 (paceRequest) must wait for shared 2000ms backoff")
    }

    @Test
    fun `SmbProvider cleanStaleData preserves items on transient FAILED dir error while pruning NOT_FOUND dirs`() = runTest {
        val baseFiles = linkedMapOf(
            "Movies/GoodDir/Matrix.1999.1080p.mkv" to InMemorySmbTransport.Entry(size = 8_000_000_000L),
            "Movies/FlakyDir/Inception.2010.1080p.mkv" to InMemorySmbTransport.Entry(size = 7_000_000_000L),
            "Movies/DeletedDir/OldMovie.2000.1080p.mkv" to InMemorySmbTransport.Entry(size = 5_000_000_000L),
        )
        var simulateCleanErrors = false
        val inner = InMemorySmbTransport(baseFiles)
        val transport = object : SmbTransport by inner {
            override suspend fun listDirectory(
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String,
            ): List<SmbFileEntry> {
                val norm = normalizeSmbRelativePath(relativePath)
                if (simulateCleanErrors) {
                    when (norm) {
                        "Movies/FlakyDir" -> throw ServerException(ServerFailure.FAILED, "Transient SMB error")
                        "Movies/DeletedDir" -> throw ServerException(ServerFailure.NOT_FOUND, "Directory removed")
                    }
                }
                return inner.listDirectory(location, credentials, relativePath)
            }
        }
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            syncSavedItems = { _, _ -> },
            removeSavedItems = {},
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS",
                customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += conn.id

        provider.reindex(conn.id)
        assertEquals(3, provider.indexSummary(conn.id)?.movieCount)

        // During Clean: DeletedDir (NOT_FOUND) is pruned, while FlakyDir (FAILED) and GoodDir are preserved!
        simulateCleanErrors = true
        val cleaned = provider.cleanStaleData(listOf(conn))
        assertEquals(1, cleaned)
        val after = assertNotNull(provider.cachedIndexOrLoad(conn.id))
        val remainingNames = after.libraries["Movies"]!!.movies.map { it.parsedTitle }.toSet()
        assertEquals(setOf("Matrix", "Inception"), remainingNames)
    }

    @Test
    fun `SmbProvider onScanComplete followed by unchanged enrichment restores catalogVersion without persisting`() = runTest {
        var now = 10_000L
        val files = linkedMapOf(
            "Movies/Matrix.1999.1080p.mkv" to InMemorySmbTransport.Entry(size = 8_000_000_000L),
        )
        val transport = InMemorySmbTransport(files)
        val storage = mutableMapOf<String, String>()
        var diskWrites = 0
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { SmbHttpResponse(status = 500, body = "Server Error") },
            delayFn = {},
        )
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v ->
                diskWrites++
                if (v == null) storage.remove(k) else storage[k] = v
            },
            indexStorageClear = storage::clear,
            nowMs = { now },
            syncSavedItems = { _, _ -> },
            removeSavedItems = {},
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS",
                customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += conn.id

        provider.reindex(conn.id)
        val versionAfterFirst = provider.catalogVersion(conn.id)
        assertEquals(1, diskWrites)
        assertEquals(10_000L, versionAfterFirst)

        // Second reindex: item still un-enriched so onScanComplete runs, TMDB still returns 500 -> libraryChanged == false!
        // Must NOT persist and must restore catalogVersion to 10_000L (no in-memory drift).
        now = 99_000L
        provider.reindex(conn.id)
        assertEquals(1, diskWrites)
        assertEquals(versionAfterFirst, provider.catalogVersion(conn.id))
    }
}
