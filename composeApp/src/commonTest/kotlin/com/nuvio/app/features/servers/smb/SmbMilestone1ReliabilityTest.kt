package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.normalizeEphemeralArtUrl
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerSession
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbMilestone1ReliabilityTest {

    @AfterTest
    fun tearDown() {
        MetaDetailsRepository.clearMemoryCache()
    }

    private class FakeArtTransport(
        val files: LinkedHashMap<String, FakeEntry> = linkedMapOf(),
        val artPort: Int = 45678,
        val artToken: String = "tok-session-1",
    ) : SmbTransport {
        data class FakeEntry(
            val size: Long = 1_500_000_000L,
            val mtime: Long = 1_700_000_000_000L,
            val text: String? = null,
        )

        var listCalls = 0
        var registerStreamCalls = 0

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

        override fun buildArtworkUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): String = SmbArtworkLink.buildUrl(
            port = artPort,
            connectionId = connectionId,
            relativePath = relativePath,
            sessionToken = artToken,
        )

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle {
            registerStreamCalls++
            return SmbStreamHandle("http://127.0.0.1:$artPort/smb/tok-$registerStreamCalls/$fileName", "tok-$registerStreamCalls")
        }

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    @Test
    fun enricherDecodesOver1MbTmdbResponseAndTreatsTruncatedJsonAsTransientFailure() = runTest {
        val largePadding = "x".repeat(1_200_000) // > 1 MB payload simulating large credits/images response
        val largeValidDetailJson = """
            {
              "id": 603,
              "title": "The Matrix",
              "overview": "$largePadding",
              "release_date": "1999-03-31",
              "poster_path": "/matrix-poster.jpg",
              "backdrop_path": "/matrix-backdrop.jpg",
              "external_ids": { "imdb_id": "tt0133093" }
            }
        """.trimIndent()
        assertTrue(largeValidDetailJson.length > 1_048_576, "Payload must exceed old 1 MB limit")

        val largeEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                when {
                    "/search/movie" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-31","popularity":99.0}]}""",
                    )
                    "/movie/603" in url -> SmbHttpResponse(status = 200, body = largeValidDetailJson)
                    else -> SmbHttpResponse(status = 404, body = "{}")
                }
            },
        )
        val okAttempt = largeEnricher.enrichMovieAttempt("The Matrix", 1999, SmbExternalIds(), SmbRichMetadata())
        val enriched = assertIs<SmbEnrichAttempt.Enriched>(okAttempt)
        assertEquals("https://image.tmdb.org/t/p/w500/matrix-poster.jpg", enriched.result.metadata.posterUrl)
        assertEquals("tt0133093", enriched.result.externalIds.imdb)

        // Truncated TMDB response MUST return TransientFailure (NEVER NotFound, which poisons 24h negative cache!)
        val truncatedEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                when {
                    "/search/movie" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-31","popularity":99.0}]}""",
                    )
                    "/movie/603" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"id":603,"title":"The Matrix","overview":"cut off...[truncated]""",
                    )
                    else -> SmbHttpResponse(status = 404, body = "{}")
                }
            },
        )
        val truncatedAttempt = truncatedEnricher.enrichMovieAttempt("The Matrix", 1999, SmbExternalIds(), SmbRichMetadata())
        assertEquals(SmbEnrichAttempt.TransientFailure, truncatedAttempt)

        // Malformed JSON on search endpoint also returns TransientFailure
        val malformedEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { SmbHttpResponse(status = 200, body = "{not-valid-json") },
        )
        val malformedAttempt = malformedEnricher.enrichMovieAttempt("The Matrix", 1999, SmbExternalIds(), SmbRichMetadata())
        assertEquals(SmbEnrichAttempt.TransientFailure, malformedAttempt)
    }

    @Test
    fun indexerRetryNegativeCacheBypasses24hNegativeCacheAndRefetchesMissingPoster() = runTest {
        val now = 1_750_000_000_000L
        val transport = FakeArtTransport(
            linkedMapOf(
                "Movies/Inception (2010)/Inception.2010.mkv" to FakeArtTransport.FakeEntry(),
            ),
        )
        var tmdbHealthy = false
        var tmdbCalls = 0
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbCalls++
                if (!tmdbHealthy) {
                    // Simulate an initial NotFound that enters negative cache
                    SmbHttpResponse(status = 200, body = """{"results":[]}""")
                } else if ("/search/movie" in url) {
                    SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":27205,"title":"Inception","release_date":"2010-07-16","popularity":100.0}]}""",
                    )
                } else {
                    SmbHttpResponse(
                        status = 200,
                        body = """{"id":27205,"title":"Inception","release_date":"2010-07-16","poster_path":"/inception.jpg"}""",
                    )
                }
            },
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { now })
        val location = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)

        val lib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE)
        val first = indexer.indexLibrary(
            connectionId = "conn-1",
            location = location,
            credentials = creds,
            library = lib,
            previous = null,
            forceRefresh = true,
        )
        assertNull(first.movies.single().metadata.posterUrl)
        assertNotNull(
            first.movies.single().metadata.tmdbLastAttemptEpochMs,
            "Initial miss should record tmdbLastAttemptEpochMs negative cache",
        )

        // Now TMDB recovers; retryNegativeCache = true must bypass 24h negative cache and recover poster
        tmdbHealthy = true
        val retried = indexer.indexLibrary(
            connectionId = "conn-1",
            location = location,
            credentials = creds,
            library = lib,
            previous = first,
            forceRefresh = true,
            retryNegativeCache = true,
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w500/inception.jpg",
            retried.movies.single().metadata.posterUrl,
        )
        assertNull(
            retried.movies.single().metadata.tmdbLastAttemptEpochMs,
            "Recovered item should clear tmdbLastAttemptEpochMs",
        )
        assertTrue(tmdbCalls >= 3)
    }

    @Test
    fun indexerForceRefreshRebuildsStaleMetadataAndPreservesFallbackOnTransientFailure() = runTest {
        val now = 1_750_000_000_000L
        val transport = FakeArtTransport(
            linkedMapOf(
                "Movies/Inception (2010)/Inception.2010.mkv" to FakeArtTransport.FakeEntry(),
            ),
        )
        var mode = "stale"
        var tmdbCalls = 0
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbCalls++
                when (mode) {
                    "offline" -> SmbHttpResponse(status = 503, body = "unavailable")
                    "stale" -> if ("/search/movie" in url) {
                        SmbHttpResponse(
                            status = 200,
                            body = """{"results":[{"id":100,"title":"Inception","release_date":"2010-07-16","popularity":10.0}]}""",
                        )
                    } else {
                        SmbHttpResponse(
                            status = 200,
                            body = """{"id":100,"title":"Wrong Match","release_date":"2010-07-16","poster_path":"/old-poster.jpg"}""",
                        )
                    }
                    else -> if ("/search/movie" in url) {
                        SmbHttpResponse(
                            status = 200,
                            body = """{"results":[{"id":27205,"title":"Inception","release_date":"2010-07-16","popularity":100.0}]}""",
                        )
                    } else {
                        SmbHttpResponse(
                            status = 200,
                            body = """{"id":27205,"title":"Inception","release_date":"2010-07-16","poster_path":"/fresh-poster.jpg"}""",
                        )
                    }
                }
            },
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { now })
        val location = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)
        val lib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE)

        val initial = indexer.indexLibrary("conn-1", location, creds, lib, previous = null)
        assertEquals("Wrong Match", initial.movies.single().metadata.title)
        assertEquals("https://image.tmdb.org/t/p/w500/old-poster.jpg", initial.movies.single().metadata.posterUrl)

        // Force rebuild while TMDB is offline must NOT wipe existing cover/metadata
        mode = "offline"
        val offlineRetry = indexer.indexLibrary(
            connectionId = "conn-1",
            location = location,
            credentials = creds,
            library = lib,
            previous = initial,
            forceRefresh = true,
            forceRebuildMetadata = true,
        )
        assertEquals("https://image.tmdb.org/t/p/w500/old-poster.jpg", offlineRetry.movies.single().metadata.posterUrl)

        // Force rebuild once TMDB is healthy must overwrite stale metadata even with retryNegativeCache = false
        mode = "fresh"
        val callsBeforeForce = tmdbCalls
        val rebuilt = indexer.indexLibrary(
            connectionId = "conn-1",
            location = location,
            credentials = creds,
            library = lib,
            previous = offlineRetry,
            forceRefresh = true,
            retryNegativeCache = false,
            forceRebuildMetadata = true,
        )
        assertTrue(tmdbCalls > callsBeforeForce, "forceRebuildMetadata = true must re-query TMDB even for already-enriched items")
        assertEquals("Inception", rebuilt.movies.single().metadata.title)
        assertEquals("https://image.tmdb.org/t/p/w500/fresh-poster.jpg", rebuilt.movies.single().metadata.posterUrl)
        assertEquals(27205, rebuilt.movies.single().externalIds.tmdb)
    }

    @Test
    fun indexerRetryNegativeCacheHitsFastPathWhenAllItemsHaveCoversAndRetriesOnlyMissingOnes() = runTest {
        val now = 1_750_000_000_000L
        val files = linkedMapOf(
            "Movies/Matrix (1999)/The.Matrix.1999.mkv" to FakeArtTransport.FakeEntry(),
            "Movies/HomeVideo (2020)/HomeVideo.2020.mkv" to FakeArtTransport.FakeEntry(),
            "Movies/HomeVideo (2020)/poster.jpg" to FakeArtTransport.FakeEntry(size = 10_000L),
        )
        val transport = FakeArtTransport(files)
        var tmdbCalls = 0
        var allowNoCoverFetch = false
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                tmdbCalls++
                when {
                    "Matrix" in url && "/search/movie" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-31","popularity":99.0}]}""",
                    )
                    "/movie/603" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"id":603,"title":"The Matrix","release_date":"1999-03-31","poster_path":"/matrix.jpg"}""",
                    )
                    "HomeVideo" in url && "/search/movie" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":999,"title":"HomeVideo","release_date":"2020-01-01","popularity":10.0}]}""",
                    )
                    "/movie/999" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"id":999,"title":"HomeVideo","release_date":"2020-01-01","poster_path":null}""",
                    )
                    "MissingCover" in url && "/search/movie" in url -> if (!allowNoCoverFetch) {
                        SmbHttpResponse(status = 200, body = """{"results":[]}""")
                    } else {
                        SmbHttpResponse(
                            status = 200,
                            body = """{"results":[{"id":777,"title":"MissingCover","release_date":"2022-01-01","popularity":50.0}]}""",
                        )
                    }
                    "/movie/777" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"id":777,"title":"MissingCover","release_date":"2022-01-01","poster_path":"/recovered.jpg"}""",
                    )
                    else -> SmbHttpResponse(status = 404, body = "{}")
                }
            },
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { now })
        val location = SmbLocation.parse("smb://192.168.1.50/Media").location
        val creds = SmbCredentials.fromInputs("", "", "", guest = true)
        val lib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE)

        // 1. Initial scan enriches Matrix (TMDB poster) + HomeVideo (enriched with local poster.jpg)
        val first = indexer.indexLibrary("conn-1", location, creds, lib, previous = null)
        assertEquals(2, first.movies.size)

        // 2. Manual Update All (retryNegativeCache = true) when all items already have covers hits fast-path: 0 TMDB calls!
        val callsBeforeFastPath = tmdbCalls
        val fastPath = indexer.indexLibrary("conn-1", location, creds, lib, previous = first, retryNegativeCache = true)
        assertEquals(callsBeforeFastPath, tmdbCalls, "retryNegativeCache = true must still hit fast-path when all items have covers")
        assertEquals(2, fastPath.movies.size)

        // 3. Add MissingCover that initially hits negative cache, then recovers on manual Update All (retryNegativeCache = true)
        files["Movies/MissingCover (2022)/MissingCover.2022.mkv"] = FakeArtTransport.FakeEntry()
        val withNegCached = indexer.indexLibrary("conn-1", location, creds, lib, previous = fastPath)
        val negItem = withNegCached.movies.first { it.parsedTitle == "MissingCover" }
        assertNull(negItem.metadata.posterUrl)
        assertNotNull(negItem.metadata.tmdbLastAttemptEpochMs)

        allowNoCoverFetch = true
        val callsBeforeRetry = tmdbCalls
        val recovered = indexer.indexLibrary(
            connectionId = "conn-1",
            location = location,
            credentials = creds,
            library = lib,
            previous = withNegCached,
            forceRefresh = false,
            retryNegativeCache = true,
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w500/recovered.jpg",
            recovered.movies.first { it.parsedTitle == "MissingCover" }.metadata.posterUrl,
        )
        // Must ONLY query TMDB for MissingCover (search + detail = 2 calls), NOT re-query Matrix or HomeVideo!
        assertEquals(callsBeforeRetry + 2, tmdbCalls, "Manual Update All must retry only the missing-cover item")
    }

    @Test
    fun statelessArtworkUrlsServeOver500LocalPostersWithoutEvictionAndNormalizeEphemeralUrl() = runTest {
        val files = linkedMapOf<String, FakeArtTransport.FakeEntry>()
        for (i in 0 until 520) {
            files["Movies/Movie $i (2020)/Movie.$i.2020.mkv"] = FakeArtTransport.FakeEntry()
            files["Movies/Movie $i (2020)/poster.jpg"] = FakeArtTransport.FakeEntry(size = 20_000L)
        }
        val transport = FakeArtTransport(files)
        val disk = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { disk[it] },
            indexStorageWrite = { id, raw -> if (raw == null) disk.remove(id) else disk[id] = raw },
            indexStorageClear = { disk.clear() },
            syncSavedItems = { _, _ -> },
            removeSavedItems = { _ -> },
        )
        val session = ServerSession(
            connection = ServerConnection(
                id = "conn-520",
                providerId = SmbProvider.ID,
                name = "BigNAS",
                address = "smb://192.168.1.50/Media",
                remoteServerId = "192.168.1.50:445/media",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "cred-520",
                libraries = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                enabled = true,
            ),
            token = SmbCredentials.fromInputs("", "", "", guest = true).encode(),
        )

        val lib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val page = provider.libraryPage(session, library = lib, start = 0, limit = 600)
        assertEquals(520, page.items.size)
        val missingPosters = page.items.count { it.preview.poster.isNullOrBlank() }
        assertEquals(0, missingPosters, "All 520 local posters must resolve without 200-entry eviction")
        assertEquals(0, transport.registerStreamCalls, "Stateless artwork URLs must not register eager stream handles")

        val samplePoster = page.items.first().preview.poster!!
        assertTrue(samplePoster.contains("/smb-art/"))
        val rotatedPortUrl = samplePoster.replace(":45678/", ":59999/").replace("tok-session-1", "tok-session-2")
        assertEquals(
            normalizeEphemeralArtUrl(samplePoster),
            normalizeEphemeralArtUrl(rotatedPortUrl),
            "/smb-art/ loopback URL must normalize stably across port/token restarts",
        )
    }

    @Test
    fun evictMemoryIndexesDetailsFromCacheOnlyUnifiedStatsFastPathAndNegativeCacheEpochHeal() = runTest {
        val disk = mutableMapOf<String, String>()
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val transport = FakeArtTransport(
            linkedMapOf(
                "Movies/Dune (2021)/Dune.2021.mkv" to FakeArtTransport.FakeEntry(),
                "Movies/Dune (2021)/Dune.2021.nfo" to FakeArtTransport.FakeEntry(
                    size = 256L,
                    text = "<movie><title>Dune</title><year>2021</year><plot>Arrakis</plot></movie>",
                ),
            ),
        )
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { disk[it] },
            indexStorageWrite = { id, raw -> if (raw == null) disk.remove(id) else disk[id] = raw },
            indexStorageClear = { disk.clear() },
            syncSavedItems = { _, _ -> },
            removeSavedItems = { _ -> },
        )
        val session = ServerSession(
            connection = ServerConnection(
                id = "conn-heap",
                providerId = SmbProvider.ID,
                name = "HeapNAS",
                address = "smb://192.168.1.51/Media",
                remoteServerId = "192.168.1.51:445/media",
                remoteUserId = "guest",
                userName = "Guest",
                credentialRef = "cred-heap",
                libraries = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                enabled = true,
            ),
            token = SmbCredentials.fromInputs("", "", "", guest = true).encode(),
        )

        // 1. Cold detailsFromCacheOnly must return null WITHOUT scanning SMB
        assertNull(provider.detailsFromCacheOnly(session, "movie:nonexistent"))
        assertEquals(0, transport.listCalls, "detailsFromCacheOnly must never trigger cold SMB scan")

        // 2. Index once, verify negativeCacheEpoch is written and warm detailsFromCacheOnly works
        val moviesLib = ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val items = provider.libraryPage(session, library = moviesLib, start = 0, limit = 50).items
        assertEquals(1, items.size)
        assertEquals(1, provider.memoryIndexCountForTest())
        val savedRaw = assertNotNull(disk["conn-heap"])
        val decoded = json.decodeFromString<SmbConnectionIndex>(savedRaw)
        assertEquals(SMB_NEGATIVE_CACHE_EPOCH, decoded.negativeCacheEpoch)

        // Warm detailsFromCacheOnly returns movie details without hitting SMB again
        val listCallsBeforeCacheDetails = transport.listCalls
        val duneItemId = assertNotNull(ServerItemRef.parse(items.single().preview.id)).itemId
        val cachedDetails = provider.detailsFromCacheOnly(session, duneItemId)
        assertNotNull(cachedDetails)
        assertEquals("Dune", cachedDetails.meta.name)
        assertEquals(listCallsBeforeCacheDetails, transport.listCalls)

        // 3. Evict memory indexes -> memory count drops to 0, unifiedStatsFor still returns accurate counts
        provider.evictMemoryIndexes()
        assertEquals(0, provider.memoryIndexCountForTest())
        val stats = provider.unifiedStatsFor(listOf(session.connection), setOf("conn-heap"))
        assertEquals(1, stats.movieCount)
        assertEquals(1, stats.fileCount)
        assertEquals(0, provider.memoryIndexCountForTest(), "unifiedStatsFor must NOT re-hydrate evicted memory indexes")

        // 4. Simulate legacy beta2 index (negativeCacheEpoch = 0) with poisoned tmdbLastAttemptEpochMs -> heals on load
        //    and lets a normal refresh retry TMDB without needing forceRebuildMetadata.
        var tmdbRetryCalls = 0
        val healingProvider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(
                apiKeyProvider = { "test-key" },
                httpRawGet = { url ->
                    tmdbRetryCalls++
                    when {
                        "/search/movie" in url -> SmbHttpResponse(
                            status = 200,
                            body = """{"results":[{"id":438631,"title":"Dune","release_date":"2021-09-15","popularity":99.0}]}""",
                        )
                        "/movie/438631" in url -> SmbHttpResponse(
                            status = 200,
                            body = """{"id":438631,"title":"Dune","release_date":"2021-09-15","poster_path":"/dune-healed.jpg"}""",
                        )
                        else -> SmbHttpResponse(status = 404, body = "{}")
                    }
                },
            ),
            indexStorageRead = { disk[it] },
            indexStorageWrite = { id, raw -> if (raw == null) disk.remove(id) else disk[id] = raw },
            indexStorageClear = { disk.clear() },
            syncSavedItems = { _, _ -> },
            removeSavedItems = { _ -> },
        )
        val poisonedLegacy = decoded.copy(
            negativeCacheEpoch = 0,
            libraries = decoded.libraries.mapValues { (_, lib) ->
                lib.copy(
                    movies = lib.movies.map { m ->
                        m.copy(
                            metadata = m.metadata.copy(
                                posterUrl = null,
                                tmdbEnriched = false,
                                tmdbLastAttemptEpochMs = 1_750_000_000_000L,
                            ),
                        )
                    },
                )
            },
        )
        disk["conn-heap"] = json.encodeToString(poisonedLegacy)
        healingProvider.ensureLibraryIndexed(
            session = session,
            library = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE),
            forceRefresh = true,
            forceRebuildMetadata = false,
        )
        assertTrue(tmdbRetryCalls >= 2, "Legacy negativeCacheEpoch=0 index must clear poisoned tmdbLastAttemptEpochMs and retry TMDB")
        val healedDetails = healingProvider.detailsFromCacheOnly(session, duneItemId)
        assertEquals("https://image.tmdb.org/t/p/w500/dune-healed.jpg", healedDetails?.meta?.poster)
        val persistedAfterHeal = json.decodeFromString<SmbConnectionIndex>(assertNotNull(disk["conn-heap"]))
        assertEquals(SMB_NEGATIVE_CACHE_EPOCH, persistedAfterHeal.negativeCacheEpoch)
        assertTrue(
            persistedAfterHeal.libraries.values.all { lib -> lib.movies.all { it.metadata.tmdbLastAttemptEpochMs == null } },
        )
    }

    @Test
    fun metaDetailsRepositoryCapsInMemoryLruCacheAt30AndClearsOnMemoryTrim() {
        MetaDetailsRepository.clearMemoryCache()
        assertEquals(0, MetaDetailsRepository.cachedMemoryEntryCountForTest())

        for (i in 1..45) {
            MetaDetailsRepository.putCachedMetaForTest(
                type = "movie",
                id = "tt${1000000 + i}",
                meta = MetaDetails(
                    id = "tt${1000000 + i}",
                    type = "movie",
                    name = "Movie $i",
                ),
            )
        }
        assertEquals(
            30,
            MetaDetailsRepository.cachedMemoryEntryCountForTest(),
            "MetaDetailsRepository in-memory cache must stay bounded at 30 entries",
        )

        MetaDetailsRepository.clearMemoryCache()
        assertEquals(0, MetaDetailsRepository.cachedMemoryEntryCountForTest())
    }
}
