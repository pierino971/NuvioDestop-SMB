package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryLocalState
import com.nuvio.app.features.library.LibraryStoragePayloadCodec
import com.nuvio.app.features.library.deduplicateServerLibraryItems
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class SmbPerformanceAndHardeningTest {

    private class CountingFakeTransport(
        val files: LinkedHashMap<String, FakeFile>,
    ) : SmbTransport {
        data class FakeFile(
            val size: Long,
            val mtime: Long = 1_700_000_000_000L,
            val text: String? = null,
        )

        var listCalls = 0
        var readTextCalls = 0

        override val isSupported: Boolean = true

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck(serverName = location.defaultDisplayName)

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> {
            listCalls++
            val prefix = normalizeSmbRelativePath(relativePath).let { if (it.isEmpty()) "" else "$it/" }
            val dirs = linkedSetOf<String>()
            val entries = mutableListOf<SmbFileEntry>()
            for ((path, file) in files) {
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
                        sizeBytes = file.size,
                        lastModifiedEpochMs = file.mtime,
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
        ): String? {
            readTextCalls++
            return files[normalizeSmbRelativePath(relativePath)]?.text
        }

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = SmbStreamHandle(token = "t", url = "http://127.0.0.1:12345/smb/t/$fileName")

        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    @Test
    fun `large scale O(N) merging handles 1000+ movies, series, and library items swiftly`() {
        val movies = (1..1000).flatMap { i ->
            listOf(
                SmbIndexedMovie(
                    id = "m-a-$i",
                    libraryId = "lib1",
                    parsedTitle = "Movie $i",
                    parsedYear = 2000 + (i % 25),
                    externalIds = SmbExternalIds(tmdb = i.toLong()),
                    metadata = SmbRichMetadata(title = "Movie $i", tmdbEnriched = false),
                    files = listOf(SmbMediaFile("a/m$i.mkv", "m$i.mkv", 1000L, 1L, "MKV")),
                ),
                SmbIndexedMovie(
                    id = "m-b-$i",
                    libraryId = "lib2",
                    parsedTitle = "Movie $i",
                    parsedYear = 2000 + (i % 25),
                    externalIds = SmbExternalIds(tmdb = i.toLong(), imdb = "tt${1000000 + i}"),
                    metadata = SmbRichMetadata(title = "Movie $i", tmdbEnriched = true),
                    files = listOf(SmbMediaFile("b/m$i.mkv", "m$i.mkv", 2000L, 2L, "MKV")),
                ),
            )
        }
        val series = (1..800).flatMap { i ->
            listOf(
                SmbIndexedSeries(
                    id = "s-a-$i",
                    libraryId = "lib1",
                    parsedTitle = "Show $i",
                    parsedYear = 2010,
                    externalIds = SmbExternalIds(tmdb = (10_000 + i).toLong()),
                    metadata = SmbRichMetadata(title = "Show $i", tmdbEnriched = true),
                    episodes = listOf(SmbIndexedEpisode("s-a-$i:s1e1", "s-a-$i", 1, 1)),
                ),
                SmbIndexedSeries(
                    id = "s-b-$i",
                    libraryId = "lib2",
                    parsedTitle = "Show $i",
                    parsedYear = 2012,
                    externalIds = SmbExternalIds(tmdb = (10_000 + i).toLong()),
                    metadata = SmbRichMetadata(title = "Show $i", tmdbEnriched = true),
                    episodes = listOf(SmbIndexedEpisode("s-b-$i:s2e1", "s-b-$i", 2, 1)),
                ),
            )
        }
        val libraryItems = (1..1000).flatMap { i ->
            listOf(
                LibraryItem(
                    id = ServerItemRef("c1", "m-$i").encode(),
                    type = "movie",
                    name = "Movie $i",
                    tmdbId = i,
                    poster = null,
                    savedAtEpochMs = 100L,
                ),
                LibraryItem(
                    id = ServerItemRef("c2", "m-$i").encode(),
                    type = "movie",
                    name = "Movie $i",
                    tmdbId = i,
                    poster = "https://img/$i.jpg",
                    savedAtEpochMs = 200L,
                ),
            )
        }

        val mark = TimeSource.Monotonic.markNow()
        val mergedMovies = SmbIndexer.mergeEnrichedMovies(movies)
        val mergedSeries = SmbIndexer.mergeEnrichedSeries(series)
        val dedupedLibrary = deduplicateServerLibraryItems(libraryItems)
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds

        assertEquals(1000, mergedMovies.size)
        assertEquals(2, mergedMovies.first().files.size)
        assertEquals(800, mergedSeries.size)
        assertEquals(2, mergedSeries.first().episodes.size)
        assertEquals(1000, dedupedLibrary.size)
        assertTrue(dedupedLibrary.all { it.poster != null })
        assertTrue(elapsedMs < 5_000L, "Expected O(N) merging under 5s, took ${elapsedMs}ms")
    }

    @Test
    fun `unchanged NFO files are reused from cache without re-reading SMB`() = runTest {
        val nfoContent = """
            <movie>
              <title>Custom NFO Title</title>
              <year>1999</year>
              <uniqueid type="imdb">tt0133093</uniqueid>
            </movie>
        """.trimIndent()
        val files = linkedMapOf(
            "Matrix/The.Matrix.1999.1080p.mkv" to CountingFakeTransport.FakeFile(size = 5_000_000_000L, mtime = 1000L),
            "Matrix/movie.nfo" to CountingFakeTransport.FakeFile(size = nfoContent.length.toLong(), mtime = 1000L, text = nfoContent),
        )
        val transport = CountingFakeTransport(files)
        val enricher = SmbMetadataEnricher(apiKeyProvider = { "" })
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { 50_000L })
        val location = SmbLocation(host = "nas.local", share = "Movies")
        val creds = SmbCredentials(guest = true)
        val lib = ServerLibrary(id = "", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true)

        val first = indexer.indexLibrary("c1", location, creds, lib, previous = null)
        assertEquals(1, transport.readTextCalls)
        assertEquals("Custom NFO Title", first.movies.single().displayTitle)
        assertEquals("tt0133093", first.movies.single().externalIds.imdb)

        // Add a second movie while leaving Matrix/movie.nfo untouched -> must NOT re-read Matrix/movie.nfo!
        files["Inception/Inception.2010.1080p.mkv"] = CountingFakeTransport.FakeFile(size = 4_000_000_000L, mtime = 2000L)
        val second = indexer.indexLibrary("c1", location, creds, lib, previous = first)
        assertEquals(1, transport.readTextCalls, "Unchanged movie.nfo should not be re-read")
        assertEquals(2, second.movies.size)
        assertEquals("Custom NFO Title", second.movies.first { it.externalIds.imdb == "tt0133093" }.displayTitle)

        // Modify movie.nfo mtime -> MUST re-read!
        val updatedNfo = nfoContent.replace("Custom NFO Title", "Updated NFO Title")
        files["Matrix/movie.nfo"] = CountingFakeTransport.FakeFile(size = updatedNfo.length.toLong(), mtime = 3000L, text = updatedNfo)
        val third = indexer.indexLibrary("c1", location, creds, lib, previous = second)
        assertEquals(2, transport.readTextCalls, "Modified movie.nfo must be re-read")
        assertEquals("Updated NFO Title", third.movies.first { it.externalIds.imdb == "tt0133093" }.displayTitle)
    }

    @Test
    fun `negative TMDB lookup cache avoids retrying unmatchable files until TTL expires`() = runTest {
        var now = 1_000_000L
        var tmdbCalls = 0
        val files = linkedMapOf(
            "HomeVideo_2022_XYZ.mkv" to CountingFakeTransport.FakeFile(size = 500_000_000L, mtime = 1000L),
        )
        val transport = CountingFakeTransport(files)
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = {
                tmdbCalls++
                SmbHttpResponse(status = 200, body = """{"results":[]}""")
            },
            minRequestIntervalMs = 0L,
            delayFn = {},
            nowMs = { now },
        )
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { now })
        val location = SmbLocation(host = "nas.local", share = "Videos")
        val creds = SmbCredentials(guest = true)
        val lib = ServerLibrary(id = "", name = "Videos", kind = ServerMediaKind.MOVIE, selected = true)

        val first = indexer.indexLibrary("c1", location, creds, lib, previous = null)
        assertTrue(tmdbCalls > 0)
        val callsAfterFirst = tmdbCalls
        assertFalse(first.movies.single().metadata.tmdbEnriched)
        assertEquals(now, first.movies.single().metadata.tmdbLastAttemptEpochMs)

        // Second scan 1 hour later (within 24h TTL) -> should NOT retry TMDB even with forceRefresh = true
        now += 60L * 60L * 1000L
        val second = indexer.indexLibrary("c1", location, creds, lib, previous = first, forceRefresh = true)
        assertEquals(callsAfterFirst, tmdbCalls, "Unmatchable file should not retry TMDB within negative-cache TTL")
        assertNotNull(second.movies.single().metadata.tmdbLastAttemptEpochMs)

        // Third scan after 25 hours (past 24h TTL) -> SHOULD retry TMDB!
        now += SmbIndexer.TMDB_NEGATIVE_CACHE_TTL_MS + 1_000L
        indexer.indexLibrary("c1", location, creds, lib, previous = second)
        assertTrue(tmdbCalls > callsAfterFirst, "Unmatchable file should retry TMDB once negative-cache TTL expires")
    }

    @Test
    fun `TMDB enricher retries HTTP 429 honoring Retry-After header and does not negative cache transient errors`() = runTest {
        var calls = 0
        val recordedDelays = mutableListOf<Long>()
        val enricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { url ->
                calls++
                when {
                    calls == 1 -> SmbHttpResponse(status = 429, body = "", headers = mapOf("Retry-After" to "2"))
                    "search/movie" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-30","popularity":99.0}]}""",
                    )
                    "movie/603" in url -> SmbHttpResponse(
                        status = 200,
                        body = """{"id":603,"title":"The Matrix","release_date":"1999-03-30","imdb_id":"tt0133093"}""",
                    )
                    else -> SmbHttpResponse(status = 404, body = "")
                }
            },
            minRequestIntervalMs = 0L,
            delayFn = { recordedDelays += it },
        )

        val attempt = enricher.enrichMovieAttempt("The Matrix", 1999, SmbExternalIds(), SmbRichMetadata())
        assertTrue(attempt is SmbEnrichAttempt.Enriched)
        assertEquals(603L, attempt.result.externalIds.tmdb)
        assertEquals("tt0133093", attempt.result.externalIds.imdb)
        assertEquals(listOf(2_000L), recordedDelays)

        // Verify transient 500 error returns TransientFailure (not NotFound)
        val failingEnricher = SmbMetadataEnricher(
            apiKeyProvider = { "test-key" },
            httpRawGet = { SmbHttpResponse(status = 500, body = "Internal Server Error") },
            minRequestIntervalMs = 0L,
            delayFn = {},
        )
        val failureAttempt = failingEnricher.enrichMovieAttempt("Anything", 2020, SmbExternalIds(), SmbRichMetadata())
        assertEquals(SmbEnrichAttempt.TransientFailure, failureAttempt)
    }

    @Test
    fun `LibraryStoragePayloadCodec recovers from corrupt JSON and skips persist on ephemeral SMB art URL rotation`() {
        // Corrupt JSON recovery
        val recovered = LibraryStoragePayloadCodec.decode("{corrupt truncated json...")
        assertTrue(recovered.items.isEmpty())
        assertEquals(0L, recovered.deltaCursorEventId)

        // encodeDefaults = false omits default empty lists/null fields
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(1).snapshot.token
        val item1 = LibraryItem(
            id = ServerItemRef("c1", "m-1").encode(),
            type = "movie",
            name = "Matrix",
            poster = "http://127.0.0.1:41000/smb/aaaa1111/poster.jpg",
            savedAtEpochMs = 1000L,
        )
        assertNotNull(state.completeProfileLoad(token, activeProfileId = 1, items = listOf(item1)))
        val encoded = LibraryStoragePayloadCodec.encode(state.snapshot())
        assertFalse("\"description\":null" in encoded, "encodeDefaults = false should omit null defaults")

        // Rotating only the ephemeral loopback port & token should update in memory WITHOUT requiring disk persist!
        val rotatedItem = item1.copy(poster = "http://127.0.0.1:52000/smb/bbbb2222/poster.jpg")
        val mutation = state.replaceServerConnectionItems("c1", listOf(rotatedItem))
        assertEquals(1, mutation.affectedCount)
        assertFalse(mutation.needsPersist, "Ephemeral SMB local art URL rotation must not trigger LibraryStorage rewrite")
        assertEquals(rotatedItem.poster, state.findById(item1.id)?.poster)

        // Changing a durable field (e.g. name) MUST require disk persist
        val renamedItem = rotatedItem.copy(name = "The Matrix")
        val durableMutation = state.replaceServerConnectionItems("c1", listOf(renamedItem))
        assertEquals(1, durableMutation.affectedCount)
        assertTrue(durableMutation.needsPersist)

        // Interleaved ephemeral rotation on another connection advances revision but keeps token current
        // so an in-flight persist of durableMutation is NOT silently dropped!
        val ephemeralMutation = state.replaceServerConnectionItems(
            "c1",
            listOf(renamedItem.copy(poster = "http://127.0.0.1:53000/smb/cccc3333/poster.jpg")),
        )
        assertFalse(ephemeralMutation.needsPersist)
        assertFalse(state.isCurrent(durableMutation.snapshot))
        assertTrue(state.isCurrent(durableMutation.snapshot.token))

        // Resetting/wiping state invalidates the token so stale persists cannot resurrect wiped data
        state.reset()
        assertFalse(state.isCurrent(durableMutation.snapshot.token))
    }

    @Test
    fun `SmbMapper omits bulky description from library items while keeping full details`() {
        val movie = SmbIndexedMovie(
            id = "m-1",
            libraryId = "movies",
            parsedTitle = "Dune",
            parsedYear = 2021,
            metadata = SmbRichMetadata(
                title = "Dune",
                overview = "A very long movie synopsis that should not be duplicated into LibraryItem storage.",
                posterUrl = "https://image.tmdb.org/t/p/w500/dune.jpg",
                tmdbEnriched = true,
            ),
        )
        val mapper = SmbMapper("c1")
        val libraryItem = mapper.movieLibraryItem(movie, savedAtEpochMs = 100L)
        val details = mapper.movieDetails(movie)

        assertNull(libraryItem.description)
        assertEquals(movie.metadata.overview, details.meta.description)
    }
}
