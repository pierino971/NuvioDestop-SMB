package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.servers.downloadItemToFileDetails
import com.nuvio.app.features.servers.formatExternalIdsSummary
import com.nuvio.app.features.servers.formatFileSizeWithBytes
import com.nuvio.app.features.servers.formatMediaFileDetailsReport
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.library.libraryItemKey
import com.nuvio.app.features.library.reconcileLibrarySnapshot
import com.nuvio.app.features.servers.MatchRequest
import com.nuvio.app.features.servers.ServerCatalog
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMatcher
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPlayMethod
import com.nuvio.app.features.servers.ServerPlayback
import com.nuvio.app.features.servers.ServerPlaybackEvent
import com.nuvio.app.features.servers.ServerPlaybackEventType
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackTarget
import com.nuvio.app.features.servers.ServerPlayerCapabilities
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerStreams
import com.nuvio.app.features.servers.ServerTitleQuery
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbProviderIntegrationTest {
    private val installedConnectionIds = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        installedConnectionIds.forEach { ServerRepository.remove(it) }
        installedConnectionIds.clear()
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        if (SmbPlatformBackend.isSupported) {
            ServerProviders.registered += SmbProvider.shared
        }
        ServerMatcher.shared.clear()
    }

    @Test
    fun autoDiscoversLibrariesAndIndexesMoviesSeriesNfoSubtitlesAndTmdbMetadata() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                // Movies folder: multi-version Matrix + Kodi NFO + sidecar subtitles + sample junk + Inception
                "Movies/The Matrix (1999)/The.Matrix.1999.2160p.REMUX.DV.HEVC.TrueHD.Atmos.mkv" to FakeFile(size = 60_000_000_000L),
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.BluRay.x264.mkv" to FakeFile(size = 12_000_000_000L),
                "Movies/The Matrix (1999)/The.Matrix.1999.2160p.REMUX.DV.HEVC.TrueHD.Atmos.en.srt" to FakeFile(size = 80_000L),
                "Movies/The Matrix (1999)/The.Matrix.1999.2160p.REMUX.DV.HEVC.TrueHD.Atmos.it.forced.ass" to FakeFile(size = 12_000L),
                "Movies/The Matrix (1999)/The.Matrix-sample.mkv" to FakeFile(size = 15_000_000L),
                "Movies/The Matrix (1999)/movie.nfo" to FakeFile(
                    text = """
                        <movie>
                            <title>The Matrix</title>
                            <year>1999</year>
                            <uniqueid type="imdb">tt0133093</uniqueid>
                            <uniqueid type="tmdb">603</uniqueid>
                        </movie>
                    """.trimIndent(),
                ),
                "Movies/Inception (2010)/Inception.2010.1080p.WEB-DL.mkv" to FakeFile(size = 8_000_000_000L),
                "Movies/@eaDir/Inception.2010.mkv" to FakeFile(size = 100L),
                // TV Shows folder: Breaking Bad with multi-episode and specials
                "TV Shows/Breaking Bad (2008)/tvshow.nfo" to FakeFile(
                    text = """
                        <tvshow>
                            <title>Breaking Bad</title>
                            <year>2008</year>
                            <uniqueid type="tmdb">1396</uniqueid>
                            <uniqueid type="imdb">tt0903747</uniqueid>
                            <uniqueid type="tvdb">81189</uniqueid>
                        </tvshow>
                    """.trimIndent(),
                ),
                "TV Shows/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01-E02.1080p.BluRay.mkv" to FakeFile(size = 5_000_000_000L),
                "TV Shows/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E03.1080p.BluRay.mkv" to FakeFile(size = 4_000_000_000L),
                "TV Shows/Breaking Bad (2008)/Specials/S00E01.Mini.mkv" to FakeFile(size = 500_000_000L),
            ),
        )
        val tmdbRequests = mutableListOf<String>()
        val enricher = SmbMetadataEnricher(
            httpGet = { url ->
                tmdbRequests += url
                mockTmdbResponse(url)
            },
            apiKeyProvider = { "test-tmdb-key" },
            languageProvider = { "en" },
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { 1_700_000_000_000L },
        )

        val signIn = provider.signIn("smb://192.168.1.50/Media", "kodi", "secret")
        assertEquals("smb://192.168.1.50/Media", signIn.address)
        val session = ServerSession(
            connection = com.nuvio.app.features.servers.ServerConnection(
                id = "c-smb-1",
                providerId = SmbProvider.ID,
                name = signIn.serverName,
                address = signIn.address,
                remoteServerId = signIn.serverId,
                remoteUserId = signIn.userId,
                userName = signIn.userName,
                credentialRef = "k-1",
            ),
            token = signIn.token,
        )

        val libraries = provider.libraries(session)
        assertEquals(listOf("Movies" to ServerMediaKind.MOVIE, "TV Shows" to ServerMediaKind.SERIES), libraries.map { it.name to it.kind })

        val fullSession = ServerSession(session.connection.copy(libraries = libraries), signIn.token)
        val movieLib = libraries.first { it.kind == ServerMediaKind.MOVIE }
        val seriesLib = libraries.first { it.kind == ServerMediaKind.SERIES }

        // Page 1 of Movies (limit 1 to verify pagination)
        val page1 = provider.libraryPage(fullSession, movieLib, start = 0, limit = 1)
        assertEquals(2, page1.totalCount)
        assertEquals(1, page1.items.size)
        assertEquals("Inception", page1.items.single().preview.name)
        assertEquals("https://image.tmdb.org/t/p/w500/inception.jpg", page1.items.single().preview.poster)

        val page2 = provider.libraryPage(fullSession, movieLib, start = 1, limit = 1)
        assertEquals("The Matrix", page2.items.single().preview.name)
        assertEquals("tt0133093", page2.items.single().externalIds.imdb)
        assertEquals(603L, page2.items.single().externalIds.tmdb)

        // Multi-version Matrix candidates: 4K REMUX first, then 1080p BluRay
        val matrixRef = assertNotNull(ServerItemRef.parse(page2.items.single().preview.id))
        val candidates = provider.candidates(fullSession, matrixRef.itemId)
        assertEquals(2, candidates.size)
        assertTrue(candidates.first().title.contains("4K"))
        assertEquals(60_000_000_000L, candidates.first().sizeBytes)
        assertEquals(12_000_000_000L, candidates.last().sizeBytes)

        // Playback preparation returns loopback stream + 2 sidecar subtitles, and STOP releases all tokens
        val playback = provider.preparePlayback(
            fullSession,
            ServerPlaybackRequest(
                target = candidates.first().target,
                capabilities = ServerPlayerCapabilities(directPlayAll = true),
            ),
        )
        assertEquals(ServerPlayMethod.DIRECT_PLAY, playback.playMethod)
        assertTrue(playback.url.startsWith("http://127.0.0.1:"))
        assertEquals(2, playback.subtitles.size)
        assertEquals(setOf("en", "it"), playback.subtitles.map { it.language }.toSet())
        assertEquals(3, transport.activeStreams.size)

        provider.report(fullSession, playback, ServerPlaybackEvent(ServerPlaybackEventType.STOP, 120_000L, true))
        assertTrue(transport.activeStreams.isEmpty())

        // Series indexing & lazy season episode enrichment on details()
        val seriesPage = provider.libraryPage(fullSession, seriesLib, start = 0, limit = 10)
        assertEquals(1, seriesPage.items.size)
        assertEquals("Breaking Bad", seriesPage.items.single().preview.name)
        val seriesRef = assertNotNull(ServerItemRef.parse(seriesPage.items.single().preview.id))
        val seriesDetails = provider.details(fullSession, seriesRef.itemId)
        assertEquals(3, seriesDetails.meta.videos.size)
        val ep1 = seriesDetails.meta.videos.first { it.season == 1 && it.episode == 1 }
        assertEquals("Pilot", ep1.title)
        assertEquals("2008-01-20", ep1.released)
        assertEquals("https://image.tmdb.org/t/p/w500/bb_s1e1.jpg", ep1.thumbnail)

        // Multi-episode matching: asking for S01E02 resolves to the S01E01-E02 file!
        val matchedEp2 = provider.findEpisode(fullSession, seriesRef.itemId, season = 1, episode = 2)
        assertNotNull(matchedEp2)
        assertEquals(ServerItemRef.parse(ep1.id)!!.itemId, matchedEp2.itemId)

        // Search
        val searchMovies = provider.search(fullSession, ServerMediaKind.MOVIE, listOf(movieLib), "matrix", 10)
        assertEquals(listOf("The Matrix"), searchMovies.map { it.preview.name })
        val searchSeries = provider.search(fullSession, ServerMediaKind.SERIES, listOf(seriesLib), "breaking", 10)
        assertEquals(listOf("Breaking Bad"), searchSeries.map { it.preview.name })

        // External ID lookup
        val lookupByImdb = provider.lookupTitle(
            fullSession,
            movieLib,
            ServerTitleQuery(TrackingExternalIds(imdb = "tt0133093"), name = "The Matrix", year = 1999),
        )
        assertEquals(listOf(matrixRef.itemId), lookupByImdb?.map { it.itemId })

        // Persistence: brand-new SmbProvider using same storage loads instantly with ZERO SMB calls!
        val listCallsBefore = transport.listCalls
        val tmdbCallsBefore = tmdbRequests.size
        val reloadedProvider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val cachedPage = reloadedProvider.libraryPage(fullSession, movieLib, start = 0, limit = 10)
        assertEquals(2, cachedPage.items.size)
        assertEquals(listCallsBefore, transport.listCalls)
        assertEquals(tmdbCallsBefore, tmdbRequests.size)

        // Incremental re-index: add a new movie, remove Inception; Matrix is NOT re-fetched from TMDB!
        transport.files.remove("Movies/Inception (2010)/Inception.2010.1080p.WEB-DL.mkv")
        transport.files["Movies/Interstellar (2014)/Interstellar.2014.2160p.mkv"] = FakeFile(size = 45_000_000_000L)
        val tmdbBeforeReindex = tmdbRequests.size
        val reindexed = reloadedProvider.ensureLibraryIndexed(fullSession, movieLib, forceRefresh = true)
        assertEquals(listOf("Interstellar", "The Matrix"), reindexed.movies.map { it.displayTitle })
        val newTmdbCalls = tmdbRequests.drop(tmdbBeforeReindex)
        assertTrue(newTmdbCalls.none { "movie/603" in it })
        assertTrue(newTmdbCalls.any { "search/movie" in it && "Interstellar" in it })

        // Sign out clears index cache and active streams
        reloadedProvider.signOut(fullSession)
        assertNull(storage["c-smb-1"])
    }

    @Test
    fun worksOfflineWithoutTmdbApiKeyUsingNfoAndLocalArtworkAndTitleFallbackMatch() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Dune (2021)/Dune.2021.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Dune (2021)/poster.jpg" to FakeFile(size = 50_000L),
                "Dune (2021)/fanart.jpg" to FakeFile(size = 120_000L),
                "Arrival (2016)/Arrival.2016.1080p.mkv" to FakeFile(size = 9_000_000_000L),
            ),
        )
        val offlineEnricher = SmbMetadataEnricher(
            httpGet = { error("Should not hit TMDB when API key is blank") },
            apiKeyProvider = { "" },
        )
        val provider = SmbProvider(
            transport = transport,
            enricher = offlineEnricher,
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )

        // Direct share pointing at movie folders -> auto-discovers single root library!
        val signIn = provider.signIn("smb://nas.local/Movies", "", "")
        assertEquals("Guest", signIn.userName)
        val baseSession = ServerSession(
            connection = com.nuvio.app.features.servers.ServerConnection(
                id = "c-offline",
                providerId = SmbProvider.ID,
                name = "Movies",
                address = signIn.address,
                remoteServerId = signIn.serverId,
                remoteUserId = signIn.userId,
                userName = signIn.userName,
                credentialRef = "k-off",
            ),
            token = signIn.token,
        )
        val libraries = provider.libraries(baseSession)
        assertEquals(1, libraries.size)
        assertEquals("", libraries.single().id)
        assertEquals(ServerMediaKind.MOVIE, libraries.single().kind)

        val session = ServerSession(baseSession.connection.copy(libraries = libraries), signIn.token)
        val page = provider.libraryPage(session, libraries.single(), start = 0, limit = 10)
        assertEquals(listOf("Arrival", "Dune"), page.items.map { it.preview.name })
        val dune = page.items.first { it.preview.name == "Dune" }
        assertTrue(dune.preview.poster?.startsWith("http://127.0.0.1:") == true)
        assertTrue(dune.preview.banner?.startsWith("http://127.0.0.1:") == true)

        // Title + year fallback lookup works even with NO external IDs!
        val matched = provider.lookupTitle(
            session,
            libraries.single(),
            ServerTitleQuery(TrackingExternalIds(imdb = "tt1160419"), name = "Dune", year = 2021),
        )
        assertEquals(1, matched?.size)
        assertEquals(ServerItemRef.parse(dune.preview.id)!!.itemId, matched?.single()?.itemId)

        provider.signOut(session)
    }

    @Test
    fun integratesEndToEndWithServerRepositoryCatalogStreamsAndPlayback() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.2160p.mkv" to FakeFile(size = 50_000_000_000L),
                "Movies/The Matrix (1999)/movie.nfo" to FakeFile(
                    text = "<movie><uniqueid type=\"imdb\">tt0133093</uniqueid><uniqueid type=\"tmdb\">603</uniqueid></movie>",
                ),
            ),
        )
        val enricher = SmbMetadataEnricher(
            httpGet = ::mockTmdbResponse,
            apiKeyProvider = { "test-key" },
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.home/Media",
                username = "user",
                password = "pw",
                domain = "",
                guest = false,
                displayName = "Home NAS",
                customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE)),
            )
        }
        installedConnectionIds += connection.id

        // Home definitions include SMB library row
        val rows = ServerCatalog.homeDefinitions().filter { it.serverConnectionId == connection.id }
        assertEquals(listOf("Home NAS · Movies"), rows.map { it.defaultTitle })

        // Catalog page returns The Matrix
        val page = ServerCatalog.page(CatalogTarget.Server(connection.id, "Movies", "movie"), skip = 0)
        assertEquals(listOf("The Matrix"), page.items.map { it.name })

        // External catalog lookup via ServerMatcher matches tt0133093 -> returns SMB item ref!
        assertTrue(ServerStreams.canServe("movie", "tt0133093"))
        val matcher = ServerMatcher(
            cachedMeta = { _, _ -> null },
            fetchMeta = { _, _ -> null },
            originalTitle = { _, _ -> null },
            scope = backgroundScope,
            nowMs = { 0L },
        )
        val matchedRefs = matcher.match(
            connection = connection,
            request = MatchRequest(
                kind = ServerMediaKind.MOVIE,
                parentId = "tt0133093",
                ids = TrackingExternalIds(imdb = "tt0133093", tmdb = 603L),
                name = "The Matrix",
                year = 1999,
            ),
            forceRefresh = false,
        )
        assertEquals(1, matchedRefs.size)

        // Native SMB stream lookup via ServerStreams returns SMB stream candidate
        val sources = ServerStreams.sources("movie", matchedRefs.single().encode(), season = null, episode = null)
        val smbSource = assertNotNull(sources.firstOrNull { it.addonId == "server:${connection.id}" })
        val group = smbSource.load()
        assertNull(group.error)
        assertEquals(1, group.streams.size)

        // Prepare playback through ServerPlayback
        val prepared = ServerPlayback.prepare(group.streams.single())
        assertTrue(prepared.playableDirectUrl?.startsWith("http://127.0.0.1:") == true)
        ServerPlayback.stop(prepared.playableDirectUrl)
    }

    @Test
    fun rejectsUnsupportedPlatformCleanly() = runTest {
        val unsupported = object : SmbTransport {
            override val isSupported: Boolean = false
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) = error("unused")
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = error("unused")
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int) = null
            override suspend fun openStreamUrl(connectionId: String, location: SmbLocation, credentials: SmbCredentials, relativePath: String, fileName: String, sizeBytes: Long?) = error("unused")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val provider = SmbProvider(transport = unsupported)
        val err = assertFailsWith<ServerException> {
            provider.signIn("smb://nas/Media", "", "")
        }
        assertEquals(ServerFailure.UNSUPPORTED, err.failure)
    }

    @Test
    fun excludesSmbFromCloudSyncInvalidatesHomeOnReindexAndRefreshesNewFolders() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "TV Shows/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01.mkv" to FakeFile(size = 4_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        var clock = 1_700_000_000_000L
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { clock },
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        // Connect with Movies selected and TV Shows explicitly unchecked
        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "alice",
                password = "lan-secret-password",
                domain = "",
                guest = false,
                displayName = "NAS",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = false),
                ),
            )
        }
        installedConnectionIds += connection.id

        // Unchecked folder must stay selected = false (not overwritten to true by mergeLibraries!)
        assertEquals(true, connection.libraries.first { it.id == "Movies" }.selected)
        assertEquals(false, connection.libraries.first { it.id == "TV Shows" }.selected)

        // Cloud sync snapshot MUST exclude SMB so LAN passwords never leave the device!
        val snapshot = assertNotNull(ServerRepository.syncSnapshot(1))
        assertTrue(snapshot.servers.none { it.providerId == SmbProvider.ID })
        // Applying an empty remote sync must preserve the device-only SMB connection
        assertTrue(ServerRepository.applySync(snapshot, servers = emptyList(), keys = emptySet()))
        assertNotNull(ServerRepository.connection(connection.id))

        // Home catalog cacheKey must change after reindex() so HomeRepository refreshes the row!
        val keyBefore = ServerCatalog.homeDefinitions().first { it.serverConnectionId == connection.id }.cacheKey
        clock += 5_000L
        provider.reindex(connection.id)
        val keyAfter = ServerCatalog.homeDefinitions().first { it.serverConnectionId == connection.id }.cacheKey
        assertTrue(keyBefore != keyAfter, "Home cacheKey should change after reindex: before=$keyBefore after=$keyAfter")

        // Adding a new folder on the NAS and refreshing libraries discovers it!
        transport.files["Anime/Frieren/Frieren - 01.mkv"] = FakeFile(size = 2_000_000_000L)
        ServerRepository.refreshLibraries(connection.id)
        val refreshed = assertNotNull(ServerRepository.connection(connection.id))
        assertTrue(refreshed.libraries.any { it.id == "Anime" && it.kind == ServerMediaKind.SERIES })
        // Previous unchecked choice for TV Shows is still preserved on refreshLibraries
        assertEquals(false, refreshed.libraries.first { it.id == "TV Shows" }.selected)
    }

    @Test
    fun handlesFlatDirectoriesIncrementalSubtitlesNewEpisodesOfflineSearchArtAndPagination() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                // Flat multi-movie folder with per-file posters AND a stray movie.nfo (must NOT collapse movies!)
                "Flat/Inception (2010).mkv" to FakeFile(size = 8_000_000_000L),
                "Flat/Inception (2010)-poster.jpg" to FakeFile(size = 50_000L),
                "Flat/The Matrix (1999).mkv" to FakeFile(size = 9_000_000_000L),
                "Flat/The Matrix (1999)-poster.jpg" to FakeFile(size = 60_000L),
                "Flat/Arrival (2016).mkv" to FakeFile(size = 7_000_000_000L),
                "Flat/movie.nfo" to FakeFile(text = "<movie><title>Wrong Stray</title><uniqueid type=\"tmdb\">999999</uniqueid></movie>"),
                // Series for new-episode re-enrichment test
                "TV/Breaking Bad (2008)/tvshow.nfo" to FakeFile(
                    text = "<tvshow><title>Breaking Bad</title><uniqueid type=\"tmdb\">1396</uniqueid></tvshow>",
                ),
                "TV/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01.mkv" to FakeFile(size = 3_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(
                httpGet = ::mockTmdbResponse,
                apiKeyProvider = { "test-key" },
            ),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val offlineProvider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )

        val signIn = offlineProvider.signIn(
            address = "smb://nas/Share",
            username = "",
            password = "",
            domain = "",
            guest = true,
            displayName = "Share",
            customFolders = emptyList(),
            autoAddToSaved = false,
        )
        val flatLib = ServerLibrary("Flat", "Flat", ServerMediaKind.MOVIE, selected = true)
        val session = ServerSession(
            connection = com.nuvio.app.features.servers.ServerConnection(
                id = "c-flat",
                providerId = SmbProvider.ID,
                name = "Share",
                address = signIn.address,
                remoteServerId = signIn.serverId,
                remoteUserId = signIn.userId,
                userName = signIn.userName,
                credentialRef = "k-flat",
                libraries = listOf(flatLib),
            ),
            token = signIn.token,
        )

        // All 3 movies stay separate (stray movie.nfo in flat dir did NOT collapse them!)
        // AND requesting page size 1 registers local art ONLY for the 1 item on that page (Arrival has no poster -> 0 art streams!)
        val page1 = offlineProvider.libraryPage(session, flatLib, start = 0, limit = 1)
        assertEquals(3, page1.totalCount)
        assertEquals("Arrival", page1.items.single().preview.name)
        assertEquals(0, transport.activeStreams.size)

        // Search in offline mode registers and returns each movie's OWN per-file poster (not each other's!)
        val inceptionSearch = offlineProvider.search(session, ServerMediaKind.MOVIE, listOf(flatLib), "inception", 5)
        val matrixSearch = offlineProvider.search(session, ServerMediaKind.MOVIE, listOf(flatLib), "matrix", 5)
        val inceptionPoster = assertNotNull(inceptionSearch.single().preview.poster)
        val matrixPoster = assertNotNull(matrixSearch.single().preview.poster)
        assertTrue("Inception" in inceptionPoster)
        assertTrue("Matrix" in matrixPoster)
        assertTrue(inceptionPoster != matrixPoster)

        // Adding a sidecar subtitle to Inception and re-indexing MUST pick it up (fast path must not skip!)
        transport.files["Flat/Inception (2010).en.srt"] = FakeFile(size = 40_000L)
        val reindexedFlat = offlineProvider.ensureLibraryIndexed(session, flatLib, forceRefresh = true)
        val inceptionMovie = reindexedFlat.movies.first { it.parsedTitle == "Inception" }
        assertEquals(1, inceptionMovie.files.single().subtitles.size)
        assertEquals("en", inceptionMovie.files.single().subtitles.single().language)

        // New episode added to an already-enriched season MUST invalidate enrichedSeasons for that season!
        val tvLib = ServerLibrary("TV", "TV", ServerMediaKind.SERIES, selected = true)
        val tvSession = ServerSession(
            connection = session.connection.copy(id = "c-tv", libraries = listOf(tvLib)),
            token = signIn.token,
        )
        val tvPage = provider.libraryPage(tvSession, tvLib, start = 0, limit = 10)
        val seriesId = ServerItemRef.parse(tvPage.items.single().preview.id)!!.itemId
        val details1 = provider.details(tvSession, seriesId)
        assertEquals(listOf("Pilot"), details1.meta.videos.map { it.title })

        // Now add S01E03 and re-index -> details() MUST fetch S01E03's TMDB episode title!
        transport.files["TV/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E03.mkv"] = FakeFile(size = 3_500_000_000L)
        provider.ensureLibraryIndexed(tvSession, tvLib, forceRefresh = true)
        val details2 = provider.details(tvSession, seriesId)
        val ep3 = details2.meta.videos.first { it.season == 1 && it.episode == 3 }
        assertEquals("...And the Bag's in the River", ep3.title)

        // pickBestSearchMatch must reject empty titles and unrelated candidates
        assertNull(
            pickBestSearchMatch(
                targetTitle = "My Home Vacation Video",
                targetYear = 2024,
                candidates = listOf(
                    SearchCandidate(id = 1L, title = "", originalTitle = "", year = 2024, popularity = 100.0),
                    SearchCandidate(id = 2L, title = "Completely Unrelated Film", originalTitle = "", year = 1995, popularity = 50.0),
                ),
            ),
        )

        provider.signOut(tvSession)
        offlineProvider.signOut(session)
    }

    @Test
    fun refreshLibrariesSkipsOverlappingAncestorsEnrichesEpisodeDetailsAndCleansUpOnProfileRemoval() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Media/Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Media/TV/Breaking Bad (2008)/tvshow.nfo" to FakeFile(
                    text = "<tvshow><title>Breaking Bad</title><uniqueid type=\"tmdb\">1396</uniqueid></tvshow>",
                ),
                "Media/TV/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01.mkv" to FakeFile(size = 4_000_000_000L),
                "Media2/Arrival (2016)/Arrival.2016.1080p.mkv" to FakeFile(size = 8_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(
                httpGet = ::mockTmdbResponse,
                apiKeyProvider = { "test-key" },
            ),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        // Configure nested subfolders Media/Movies and Media/TV directly (without top-level Media)
        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.home/Share",
                username = "alice",
                password = "pw",
                domain = "",
                guest = false,
                displayName = "Nested NAS",
                customFolders = listOf(
                    SmbFolderConfig("Media/Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("Media/TV", "TV", ServerMediaKind.SERIES, selected = true),
                ),
            )
        }
        installedConnectionIds += connection.id

        // Top-level "Media" MUST NOT be appended because it is an ancestor of Media/Movies & Media/TV,
        // while non-overlapping sibling "Media2" IS discovered!
        assertFalse(connection.libraries.any { it.id.equals("Media", ignoreCase = true) })
        assertTrue(connection.libraries.any { it.id == "Media/Movies" })
        assertTrue(connection.libraries.any { it.id == "Media/TV" })
        assertTrue(connection.libraries.any { it.id == "Media2" })

        // Add another unrelated folder "Anime" and refresh libraries -> still no "Media" duplication, picks up "Anime"
        transport.files["Anime/Frieren/Frieren - 01.mkv"] = FakeFile(size = 2_000_000_000L)
        ServerRepository.refreshLibraries(connection.id)
        val refreshed = assertNotNull(ServerRepository.connection(connection.id))
        assertFalse(refreshed.libraries.any { it.id.equals("Media", ignoreCase = true) })
        assertTrue(refreshed.libraries.any { it.id == "Anime" })

        // Calling details() directly with an EPISODE itemId must run enrichSeriesEpisodesIfNeeded!
        val session = assertNotNull(ServerRepository.session(connection.id))
        val tvLib = refreshed.libraries.first { it.id == "Media/TV" }
        val tvPage = provider.libraryPage(session, tvLib, start = 0, limit = 10)
        val seriesRef = assertNotNull(ServerItemRef.parse(tvPage.items.single().preview.id))
        val epRef = assertNotNull(provider.findEpisode(session, seriesRef.itemId, season = 1, episode = 1))
        val detailsByEpisodeId = provider.details(session, epRef.itemId)
        val enrichedEp = detailsByEpisodeId.meta.videos.first { it.season == 1 && it.episode == 1 }
        assertEquals("Pilot", enrichedEp.title)
        assertEquals("2008-01-20", enrichedEp.released)
        assertEquals("https://image.tmdb.org/t/p/w500/bb_s1e1.jpg", enrichedEp.thumbnail)

        // Index JSON is persisted in storage before profile removal
        assertNotNull(storage[connection.id])
        assertNotNull(provider.indexSummary(connection.id))

        // Removing the profile cleans up the SMB index JSON and in-memory state
        ServerRepository.removeProfile(com.nuvio.app.features.profiles.ProfileRepository.activeProfileId)
        installedConnectionIds.remove(connection.id)
        assertNull(storage[connection.id])
        assertNull(provider.indexSummary(connection.id))
    }

    @Test
    fun lazyTransportProviderIsNotInitializedUntilUsed() {
        var transportCreated = false
        val provider = SmbProvider(
            transportProvider = {
                transportCreated = true
                error("Transport should not be created lazily when unused")
            },
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )
        assertFalse(transportCreated)
        provider.clearConnectionLocalState("unused-conn")
        provider.clearAllLocalState()
        // Reporting STOP with no active playback tokens must not eagerly initialize transport either
        val dummyConn = com.nuvio.app.features.servers.ServerConnection(
            id = "unused-conn",
            providerId = SmbProvider.ID,
            name = "NAS",
            address = "smb://nas/Share",
            remoteServerId = "nas:445/share",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-unused",
        )
        kotlinx.coroutines.test.runTest {
            provider.report(
                ServerSession(dummyConn, ""),
                com.nuvio.app.features.servers.ServerPlaybackSession(
                    target = ServerPlaybackTarget(ServerItemRef("unused-conn", "m-1"), "file.mkv"),
                    mediaSourceId = "file.mkv",
                    url = "http://127.0.0.1:1/file.mkv",
                    headers = emptyMap(),
                    subtitles = emptyList(),
                    playSessionId = "nonexistent-token",
                    playMethod = ServerPlayMethod.DIRECT_PLAY,
                ),
                ServerPlaybackEvent(ServerPlaybackEventType.STOP, 0L, false),
            )
        }
        assertFalse(transportCreated)
    }

    @Test
    fun settingsTogglePreventsRootSubfolderOverlapAcrossRefreshAndDisabledRemoveCleansCache() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "TV Shows/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01.mkv" to FakeFile(size = 4_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        // Connect with Share root deselected and Movies selected (matching SmbSignInSheet flow)
        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS",
                customFolders = listOf(
                    SmbFolderConfig("", "Media", ServerMediaKind.MIXED, selected = false),
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                ),
            )
        }
        installedConnectionIds += connection.id

        // Toggling Share root ON in Settings MUST auto-deselect overlapping Movies & TV Shows
        ServerRepository.setLibrarySelected(connection.id, "", true)
        val afterRootOn = assertNotNull(ServerRepository.connection(connection.id))
        assertEquals(listOf(""), afterRootOn.selectedLibraries.map { it.id })

        // Adding a new folder on the NAS and refreshing libraries while Share root is selected in Settings
        // MUST NOT append "Anime" as an extra selected child library!
        transport.files["Anime/Frieren/Frieren - 01.mkv"] = FakeFile(size = 2_000_000_000L)
        ServerRepository.refreshLibraries(connection.id)
        val afterRefresh = assertNotNull(ServerRepository.connection(connection.id))
        assertEquals(listOf(""), afterRefresh.selectedLibraries.map { it.id })
        assertFalse(afterRefresh.libraries.any { it.id == "Anime" })

        // Index the connection, then DISABLE it and REMOVE it -> index cache must still be cleaned up!
        provider.reindex(connection.id)
        assertNotNull(storage[connection.id])
        assertNotNull(provider.indexSummary(connection.id))

        ServerRepository.setEnabled(connection.id, false)
        ServerRepository.remove(connection.id)
        installedConnectionIds.remove(connection.id)
        assertNull(storage[connection.id])
        assertNull(provider.indexSummary(connection.id))
    }

    @Test
    fun autoAddsIndexedSmbItemsToSavedLibraryPreservesOnCloudPullAndCleansUpOnDisableOrRemoval() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Movies/Inception (2010)/Inception.2010.1080p.mkv" to FakeFile(size = 8_000_000_000L),
                "Movies/Inception (2010)/poster.jpg" to FakeFile(size = 50_000L),
                "TV Shows/Breaking Bad (2008)/Season 01/Breaking.Bad.S01E01.mkv" to FakeFile(size = 4_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        var clock = 1_700_000_000_000L
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { clock },
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        // Default autoAddToSaved = true
        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "Media NAS",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true),
                ),
            )
        }
        installedConnectionIds += connection.id
        assertTrue(provider.isAutoAddToSavedEnabled(connection.id))

        // Re-index -> movies & series are automatically added to LibraryRepository (Saved)!
        provider.reindex(connection.id)
        val savedItems = LibraryRepository.uiState.value.items
            .filter { ServerItemRef.parse(it.id)?.connectionId == connection.id }
        assertEquals(setOf("Breaking Bad", "Inception", "The Matrix"), savedItems.map { it.name }.toSet())
        val inception = savedItems.first { it.name == "Inception" }
        assertEquals("movie", inception.type)
        assertTrue(inception.poster?.startsWith("http://127.0.0.1:") == true)
        assertEquals(clock, inception.savedAtEpochMs)
        assertTrue(LibraryRepository.isSaved(inception.id, inception.type))

        // Cloud snapshot reconciliation MUST preserve device-local SMB items!
        val localMap = savedItems.associateBy { libraryItemKey(it.id, it.type) }
        val cloudItem = LibraryItem(
            id = "tt0133093",
            type = "movie",
            name = "Cloud Matrix",
            savedAtEpochMs = 1_600_000_000_000L,
        )
        val reconciled = reconcileLibrarySnapshot(
            serverItems = listOf(cloudItem),
            localItemsByKey = localMap,
            pendingUpsertKeysByKey = emptyMap(),
            pendingDeleteKeysByKey = emptyMap(),
        )
        assertTrue(libraryItemKey(inception.id, inception.type) in reconciled.itemsByKey)
        assertTrue(libraryItemKey(cloudItem.id, cloudItem.type) in reconciled.itemsByKey)

        // Removing a movie on NAS and re-indexing removes it from Saved while keeping unchanged savedAtEpochMs
        clock += 60_000L
        transport.files.remove("Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv")
        provider.reindex(connection.id)
        val afterDelete = LibraryRepository.uiState.value.items
            .filter { ServerItemRef.parse(it.id)?.connectionId == connection.id }
        assertEquals(setOf("Breaking Bad", "Inception"), afterDelete.map { it.name }.toSet())
        assertEquals(1_700_000_000_000L, afterDelete.first { it.name == "Inception" }.savedAtEpochMs)

        // Turning autoAddToSaved OFF removes this connection's items from Saved
        provider.setAutoAddToSaved(connection.id, false)
        assertFalse(provider.isAutoAddToSavedEnabled(connection.id))
        assertTrue(
            LibraryRepository.uiState.value.items
                .none { ServerItemRef.parse(it.id)?.connectionId == connection.id },
        )

        // Turning autoAddToSaved back ON restores them from the cached index immediately
        provider.setAutoAddToSaved(connection.id, true)
        assertTrue(provider.isAutoAddToSavedEnabled(connection.id))
        assertEquals(
            setOf("Breaking Bad", "Inception"),
            LibraryRepository.uiState.value.items
                .filter { ServerItemRef.parse(it.id)?.connectionId == connection.id }
                .map { it.name }
                .toSet(),
        )

        // Removing the SMB connection cleans up all its auto-saved items
        ServerRepository.remove(connection.id)
        installedConnectionIds.remove(connection.id)
        assertTrue(
            LibraryRepository.uiState.value.items
                .none { ServerItemRef.parse(it.id)?.connectionId == connection.id },
        )
    }

    @Test
    fun syncAllEnabledConnectionsAutoIndexesUnindexedAutoAddSmbShareAndPopulatesFileCounts() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/Dune (2021)/Dune.2021.2160p.mkv" to FakeFile(size = 8_000_000_000L),
                "TV Shows/Andor/Season 01/Andor.S01E01.1080p.mkv" to FakeFile(size = 1_500_000_000L),
                "TV Shows/Andor/Season 01/Andor.S01E02.1080p.mkv" to FakeFile(size = 1_600_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { 1_700_000_000_000L },
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val connection = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "AutoIndex NAS",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true),
                ),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += connection.id

        // Before indexing, summaries has no entry and Saved has no items for this connection
        assertNull(provider.summaries.value[connection.id])

        // Opening Library calls syncAllEnabledConnectionsToSaved() -> auto-indexes and populates Saved + fileCount!
        provider.syncAllEnabledConnectionsToSaved()

        val summary = assertNotNull(provider.summaries.value[connection.id])
        assertEquals(1, summary.movieCount)
        assertEquals(1, summary.seriesCount)
        assertEquals(2, summary.episodeCount)
        assertEquals(3, summary.fileCount)

        val savedNames = LibraryRepository.uiState.value.items
            .filter { ServerItemRef.parse(it.id)?.connectionId == connection.id }
            .map { it.name }
            .toSet()
        assertEquals(setOf("Dune", "Andor"), savedNames)
    }

    @Test
    fun signInIgnoresBareHostServerNameAndUsesShareQualifiedDefaultName() = runTest {
        val bareHostTransport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
                SmbConnectionCheck(serverName = location.host) // Simulates bare host response
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) = emptyList<SmbFileEntry>()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int) = null
            override suspend fun openStreamUrl(
                connectionId: String,
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String,
                fileName: String,
                sizeBytes: Long?,
            ) = SmbStreamHandle("tok", "http://127.0.0.1:49152/smb/tok/$fileName")
            override fun releaseStream(token: String) = Unit
            override fun releaseConnectionStreams(connectionId: String) = Unit
        }
        val provider = SmbProvider(
            transport = bareHostTransport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )

        val disk1 = provider.signIn("smb://192.168.1.50/Disk1", "", "")
        val disk2 = provider.signIn("smb://192.168.1.50/Disk2/Cinema", "", "")
        assertEquals("192.168.1.50 · Disk1", disk1.serverName)
        assertEquals("192.168.1.50 · Disk2 / Cinema", disk2.serverName)
    }

    @Test
    fun preventsDuplicateCountsFromUnselectedSiblingsOverlappingSharesAndDuplicateEntries() = runTest {
        val baseTransport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Movies/#snapshot/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Movies/~\$The.Matrix.1999.1080p.mkv" to FakeFile(size = 100L),
                "Backups/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Backups/OldFilm (2001)/OldFilm.2001.mkv" to FakeFile(size = 5_000_000_000L),
            ),
        )
        // Wrap transport to simulate an SMB server returning duplicate directory entries and respecting basePath
        val duplicatingTransport = object : SmbTransport by baseTransport {
            override suspend fun listDirectory(
                location: SmbLocation,
                credentials: SmbCredentials,
                relativePath: String,
            ): List<SmbFileEntry> {
                val resolvedPath = location.resolveSharePath(relativePath)
                val list = baseTransport.listDirectory(location, credentials, resolvedPath).map { entry ->
                    if (location.basePath.isNotEmpty()) {
                        val stripped = entry.relativePath.removePrefix("${location.basePath}/").removePrefix(location.basePath)
                        entry.copy(relativePath = stripped)
                    } else {
                        entry
                    }
                }
                return list + list
            }
        }
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = duplicatingTransport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        // Connect selecting ONLY Movies (Backups sibling must NOT be silently auto-selected!)
        val conn1 = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Disk1",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS · Disk1",
                customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                autoAddToSaved = false,
            )
        }
        installedConnectionIds += conn1.id

        assertEquals(listOf("Movies"), conn1.selectedLibraries.map { it.id })
        assertFalse(conn1.libraries.first { it.id == "Backups" }.selected)

        provider.reindex(conn1.id)
        val summary1 = assertNotNull(provider.indexSummary(conn1.id))
        // Exactly 1 movie and 1 file (duplicates, #snapshot, ~$ temp file, and unselected Backups excluded!)
        assertEquals(1, summary1.movieCount)
        assertEquals(1, summary1.fileCount)

        // Add a second overlapping connection pointing directly to smb://nas.local/Disk1/Movies
        val conn2 = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Disk1/Movies",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS · Disk1 / Movies",
                customFolders = listOf(SmbFolderConfig("", "Movies", ServerMediaKind.MOVIE, selected = true)),
                autoAddToSaved = false,
            )
        }
        installedConnectionIds += conn2.id
        provider.reindex(conn2.id)

        // Unified stats across both overlapping connections must deduplicate to 1 movie / 1 file!
        val unified = provider.unifiedStatsFor(listOf(conn1, conn2), savedConnectionIds = setOf(conn1.id, conn2.id))
        assertEquals(1, unified.movieCount)
        assertEquals(1, unified.fileCount)
    }

    @Test
    fun cleanStaleDataPreservesValidSavedItemsAndRemovesDeletedFiles() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 10_000_000_000L),
                "Movies/Inception (2010)/Inception.2010.1080p.mkv" to FakeFile(size = 8_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val manualItem = LibraryItem(
            id = "tt0816692",
            type = "movie",
            name = "Interstellar",
            savedAtEpochMs = 1_700_000_000_000L,
        )
        LibraryRepository.save(manualItem)

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Cinema",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS · Cinema",
                customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += conn.id
        provider.reindex(conn.id)

        // Verify both SMB movies + manual movie exist in Saved
        assertTrue(LibraryRepository.isSaved("tt0816692", "movie"))
        assertEquals(
            setOf("The Matrix", "Inception"),
            LibraryRepository.uiState.value.items
                .filter { ServerItemRef.parse(it.id)?.connectionId == conn.id }
                .map { it.name }
                .toSet(),
        )

        // Delete Inception from the SMB share and run cleanStaleData
        transport.files.remove("Movies/Inception (2010)/Inception.2010.1080p.mkv")
        provider.cleanStaleData(listOf(conn))

        // Manual saved movie AND remaining valid SMB movie MUST still be present, while deleted Inception is gone!
        assertTrue(LibraryRepository.isSaved("tt0816692", "movie"))
        assertEquals(
            setOf("The Matrix"),
            LibraryRepository.uiState.value.items
                .filter { ServerItemRef.parse(it.id)?.connectionId == conn.id }
                .map { it.name }
                .toSet(),
        )

        LibraryRepository.remove("tt0816692")
    }

    @Test
    fun cachedIndexLoadFiltersSummaryToSelectedLibrariesOnly() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.mkv" to FakeFile(size = 8_000_000_000L),
                "Extras/Unused (2020)/Unused.2020.1080p.mkv" to FakeFile(size = 2_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val writerProvider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += writerProvider

        val conn = ServerRepository.connect(writerProvider) {
            writerProvider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS · Media",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("Extras", "Extras", ServerMediaKind.MOVIE, selected = true),
                ),
            )
        }
        installedConnectionIds += conn.id
        writerProvider.reindex(conn.id)
        assertEquals(2, writerProvider.indexSummary(conn.id)?.fileCount)

        // Deselect Extras in repository while persisted cache still contains both Movies and Extras
        ServerRepository.setLibrarySelected(conn.id, "Extras", false)

        // Fresh SmbProvider instance simulating app restart reads the cached index from storage
        val restartedProvider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val summary = restartedProvider.indexSummary(conn.id)
        assertEquals(1, summary?.movieCount)
        assertEquals(1, summary?.fileCount)
        assertEquals(1, restartedProvider.summaries.value[conn.id]?.fileCount)
    }

    @Test
    fun unitesSplitSeasonFoldersAndDifferentSeasonYearsIntoSingleSeries() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "TV Shows/Dark (2017) - Season 1/Dark.S01E01.mkv" to FakeFile(size = 2_000_000_000L),
                "TV Shows/Dark (2019) - Season 2/Dark.S02E01.mkv" to FakeFile(size = 2_000_000_000L),
                "TV Shows/The Office (2001)/Season 01/S01E01.mkv" to FakeFile(size = 1_000_000_000L),
                "TV Shows/The Office (2005)/Season 01/S01E01.mkv" to FakeFile(size = 1_000_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val conn = com.nuvio.app.features.servers.ServerConnection(
            id = "c-split-seasons",
            providerId = SmbProvider.ID,
            name = "NAS · TV",
            address = "smb://nas.local/Media",
            remoteServerId = "smb://nas.local/Media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-split-seasons",
            libraries = listOf(ServerLibrary("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true)),
        )
        val session = ServerSession(conn, SmbCredentials(guest = true).encode())

        val page = provider.libraryPage(session, conn.libraries.first(), start = 0, limit = 20)
        val darkItems = page.items.filter { it.preview.name.equals("Dark", ignoreCase = true) }
        val officeItems = page.items.filter { it.preview.name.equals("The Office", ignoreCase = true) }

        assertEquals(1, darkItems.size)
        assertEquals(2, officeItems.size)

        val darkId = ServerItemRef.parse(darkItems.single().preview.id)!!.itemId
        val darkDetails = provider.details(session, darkId)
        assertEquals(listOf(1 to 1, 2 to 1), darkDetails.meta.videos.map { it.season to it.episode })
    }

    @Test
    fun mergesPostEnrichmentLocalizedAndEnglishSeriesBySharedTmdbId() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "TV Shows/La Casa di Carta/S01E01.mkv" to FakeFile(size = 2_000_000_000L),
                "TV Shows/Money Heist/S02E01.mkv" to FakeFile(size = 2_000_000_000L),
            ),
        )
        val enricher = SmbMetadataEnricher(
            httpGet = { url ->
                when {
                    "search/tv" in url -> """{"results": [{"id": 71446, "name": "Money Heist", "original_name": "La Casa di Carta", "first_air_date": "2017-05-02", "popularity": 90.0}]}"""
                    "tv/71446/season/" in url -> """{"episodes": []}"""
                    "tv/71446" in url -> """{"id": 71446, "name": "Money Heist", "original_name": "La Casa di Carta", "first_air_date": "2017-05-02", "status": "Ended", "poster_path": "/lcdp.jpg"}"""
                    else -> """{"results": []}"""
                }
            },
            apiKeyProvider = { "test-tmdb-key" },
            languageProvider = { "en" },
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val conn = com.nuvio.app.features.servers.ServerConnection(
            id = "c-tmdb-merge",
            providerId = SmbProvider.ID,
            name = "NAS · TV",
            address = "smb://nas.local/Media",
            remoteServerId = "smb://nas.local/Media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k-tmdb-merge",
            libraries = listOf(ServerLibrary("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true)),
        )
        val session = ServerSession(conn, SmbCredentials(guest = true).encode())

        val page = provider.libraryPage(session, conn.libraries.first(), start = 0, limit = 20)
        assertEquals(1, page.items.size)
        val mergedId = ServerItemRef.parse(page.items.single().preview.id)!!.itemId
        val details = provider.details(session, mergedId)
        assertEquals(listOf(1 to 1, 2 to 1), details.meta.videos.map { it.season to it.episode })
    }

    @Test
    fun unitesSeriesSeasonsAcrossDifferentLibrariesAndConnections() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(),
            filesByHost = mapOf(
                "nas1.local" to linkedMapOf(
                    "TV/Severance/Season 01/S01E01.mkv" to FakeFile(size = 2_000_000_000L),
                ),
                "nas2.local" to linkedMapOf(
                    "TV/Severance/Season 02/S02E01.mkv" to FakeFile(size = 2_000_000_000L),
                ),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn1 = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas1.local/Disk1",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS1 · Disk1",
                customFolders = listOf(SmbFolderConfig("TV", "TV", ServerMediaKind.SERIES, selected = true)),
            )
        }
        installedConnectionIds += conn1.id

        val conn2 = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas2.local/Disk2",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS2 · Disk2",
                customFolders = listOf(SmbFolderConfig("TV", "TV", ServerMediaKind.SERIES, selected = true)),
            )
        }
        installedConnectionIds += conn2.id

        provider.reindex(conn2.id)
        provider.reindex(conn1.id)

        val session1 = ServerRepository.session(conn1.id)!!
        val page1 = provider.libraryPage(session1, conn1.libraries.first(), start = 0, limit = 20)
        assertEquals(1, page1.items.size)
        val seriesId1 = ServerItemRef.parse(page1.items.single().preview.id)!!.itemId

        val unitedDetails = provider.details(session1, seriesId1)
        assertEquals(listOf(1 to 1, 2 to 1), unitedDetails.meta.videos.map { it.season to it.episode })
        assertEquals(conn1.id, ServerItemRef.parse(unitedDetails.meta.videos[0].id)?.connectionId)
        assertEquals(conn2.id, ServerItemRef.parse(unitedDetails.meta.videos[1].id)?.connectionId)
    }

    @Test
    fun autoDiscoversSeasonHintFoldersAsOneSeriesLibraryReindexesWhenForcedAndFindsMergedEpisodes() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "TV-Series Season 1/01.mkv" to FakeFile(size = 1_000_000_000L),
                "TV-Series Season 2/01.mkv" to FakeFile(size = 1_000_000_000L),
            ),
        )
        val enricher = SmbMetadataEnricher(
            httpGet = { url ->
                when {
                    "search/tv" in url -> """{"results": [{"id": 999, "name": "TV-Series", "first_air_date": "2020-01-01", "popularity": 50.0}]}"""
                    "tv/999/season/" in url -> """{"episodes": []}"""
                    "tv/999" in url -> """{"id": 999, "name": "Initial Show Name", "first_air_date": "2020-01-01", "status": "Ended"}"""
                    else -> """{"results": []}"""
                }
            },
            apiKeyProvider = { "test-key" },
            languageProvider = { "en" },
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn("smb://nas.local/Media", "", "", "", guest = true, displayName = "NAS", customFolders = emptyList())
        }
        installedConnectionIds += conn.id

        // Share root with "TV-Series Season 1" and "TV-Series Season 2" must NOT split into 2 libraries!
        assertEquals(1, conn.libraries.size)
        assertEquals("", conn.libraries.single().id)
        assertEquals(ServerMediaKind.SERIES, conn.libraries.single().kind)

        val session = ServerRepository.session(conn.id)!!
        val page = provider.libraryPage(session, conn.libraries.single(), start = 0, limit = 20)
        assertEquals(1, page.items.size)
        assertEquals("Initial Show Name", page.items.single().preview.name)

        // Routine reindex() hits fingerprint fast-path when fingerprints match and allEnriched == true,
        // while explicit forceRebuildMetadata = true bypasses fast-path and rebuilds parsed fields.
        val persistedJson = storage[conn.id]!!
        assertTrue("\"parsedTitle\":\"TV-Series\"" in persistedJson)
        storage[conn.id] = persistedJson.replace("\"parsedTitle\":\"TV-Series\"", "\"parsedTitle\":\"Stale Legacy Title\"")
        val reloadedProvider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
        )
        val listCallsBeforeReindex = transport.listCalls
        reloadedProvider.reindex(conn.id)
        assertTrue(transport.listCalls > listCallsBeforeReindex)
        assertTrue("\"parsedTitle\":\"Stale Legacy Title\"" in storage[conn.id]!!)
        reloadedProvider.reindex(conn.id, forceRebuildMetadata = true)
        assertTrue("\"parsedTitle\":\"TV-Series\"" in storage[conn.id]!!)

        // Multi-library series on the same connection: findEpisode locates episodes in Season 2 library too
        val multiTransport = FakeSmbTransport(
            files = linkedMapOf(
                "Part1/Severance/Season 01/S01E01.mkv" to FakeFile(size = 1_000_000_000L),
                "Part2/Severance/Season 02/S02E01.mkv" to FakeFile(size = 1_000_000_000L),
            ),
        )
        val multiStorage = mutableMapOf<String, String>()
        val multiProvider = SmbProvider(
            transport = multiTransport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = multiStorage::get,
            indexStorageWrite = { k, v -> if (v == null) multiStorage.remove(k) else multiStorage[k] = v },
            indexStorageClear = multiStorage::clear,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += multiProvider
        val multiConn = ServerRepository.connect(multiProvider) {
            multiProvider.signIn(
                address = "smb://nas.local/Media",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "Multi",
                customFolders = listOf(
                    SmbFolderConfig("Part1", "Part1", ServerMediaKind.SERIES, selected = true),
                    SmbFolderConfig("Part2", "Part2", ServerMediaKind.SERIES, selected = true),
                ),
            )
        }
        installedConnectionIds += multiConn.id
        val multiSession = ServerRepository.session(multiConn.id)!!
        val p1 = multiProvider.libraryPage(multiSession, multiConn.libraries[0], start = 0, limit = 10)
        val sevId1 = ServerItemRef.parse(p1.items.single().preview.id)!!.itemId
        val foundS2E1 = multiProvider.findEpisode(multiSession, sevId1, season = 2, episode = 1)
        assertNotNull(foundS2E1)
    }

    @Test
    fun smbPreparePlaybackRejectsTranscodeAndIndexerAutoHealsStaleSeasonTitles() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Breaking Bad/1° Serie/01.avi" to FakeFile(size = 700_000_000L),
                "Breaking Bad/2' Season/02.avi" to FakeFile(size = 710_000_000L),
                "Healthy Show/Season 01/S01E01.mkv" to FakeFile(size = 1_500_000_000L),
            ),
        )
        val enricher = SmbMetadataEnricher(
            httpGet = { url -> mockTmdbResponse(url) },
            apiKeyProvider = { "test-tmdb-key" },
            languageProvider = { "en" },
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = enricher,
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { 1_700_000_000_000L },
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Series",
                username = "",
                password = "",
                domain = "",
                guest = true,
                displayName = "NAS",
                customFolders = listOf(SmbFolderConfig("", "Series", ServerMediaKind.SERIES, selected = true)),
            )
        }
        installedConnectionIds += conn.id
        val session = ServerRepository.session(conn.id)!!
        val lib = conn.libraries.single()

        // 1. preparePlayback MUST reject allowDirectPlay = false with ServerFailure.UNSUPPORTED (no transcode loop)
        val page = provider.libraryPage(session, lib, start = 0, limit = 20)
        val bbItem = page.items.first { it.preview.name == "Breaking Bad" }
        val bbRef = ServerItemRef.parse(bbItem.preview.id)!!
        val bbEp1 = provider.findEpisode(session, bbRef.itemId, season = 1, episode = 1)!!
        val epCandidates = provider.candidates(session, bbEp1.itemId)
        val err = assertFailsWith<ServerException> {
            provider.preparePlayback(
                session,
                ServerPlaybackRequest(
                    target = epCandidates.first().target,
                    capabilities = ServerPlayerCapabilities(directPlayAll = true, allowDirectPlay = false),
                ),
            )
        }
        assertEquals(ServerFailure.UNSUPPORTED, err.failure)

        // 2. Simulate a pre-fix stale cache where "Breaking Bad/ 1° Serie/01.avi" was wrongly stored as
        // parsedTitle="1° Serie" with bogus metadata, while Healthy Show has valid cached metadata.
        val location = SmbLocation.parse(conn.address).location
        val creds = SmbCredentials.decode(session.token)
        val indexer = SmbIndexer(transport = transport, enricher = enricher, nowMs = { 1_700_000_000_000L })
        val freshIndex = indexer.indexLibrary(
            connectionId = conn.id,
            location = location,
            credentials = creds,
            library = lib,
            previous = null,
            forceRefresh = false,
        )
        val healthyBefore = freshIndex.series.first { it.parsedTitle == "Healthy Show" }
            .copy(
                metadata = SmbRichMetadata(title = "Healthy Cached Title", tmdbEnriched = true),
                externalIds = SmbExternalIds(tmdb = 77777L),
            )
        val staleBreakingBad = freshIndex.series.first { it.parsedTitle == "Breaking Bad" }
            .copy(
                id = "s:stale-1-serie",
                parsedTitle = "1° Serie",
                externalIds = SmbExternalIds(tmdb = 999999L),
                metadata = SmbRichMetadata(title = "Wrong Bogus Show", tmdbEnriched = true),
            )
        val stalePrevious = freshIndex.copy(series = listOf(staleBreakingBad, healthyBefore))

        // Routine reindex with identical fingerprints (forceRefresh = false, forceRebuildMetadata = false)
        // MUST auto-bypass fast path because of stale "1° Serie" parsedTitle, heal Breaking Bad without
        // carrying over bogus metadata/tmdb ID, and preserve Healthy Show's cached metadata!
        val healed = indexer.indexLibrary(
            connectionId = conn.id,
            location = location,
            credentials = creds,
            library = lib,
            previous = stalePrevious,
            forceRefresh = false,
            forceRebuildMetadata = false,
        )
        val healedBb = healed.series.firstOrNull { it.parsedTitle == "Breaking Bad" }
        assertNotNull(healedBb, "Stale '1° Serie' entry should auto-heal into 'Breaking Bad'")
        assertTrue(healed.series.none { it.parsedTitle == "1° Serie" })
        assertTrue(healedBb.externalIds.tmdb != 999999L, "Stale bogus TMDB id must NOT carry over when parsedTitle changes")
        assertEquals(listOf(1 to 1, 2 to 2), healedBb.episodes.map { it.season to it.episode }.sortedBy { it.first })

        val keptHealthy = healed.series.firstOrNull { it.parsedTitle == "Healthy Show" }
        assertNotNull(keptHealthy)
        assertEquals("Healthy Cached Title", keptHealthy.displayTitle)
        assertEquals(77777L, keptHealthy.externalIds.tmdb)
    }

    @Test
    fun smbProviderFileDetailsCoversMovieMergedSeriesEpisodeAndPlainTextReport() = runTest {
        val transport = FakeSmbTransport(
            files = linkedMapOf(
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.BluRay.x264.AC3.mkv" to FakeFile(size = 8_589_934_592L),
                "Movies/The Matrix (1999)/The.Matrix.1999.1080p.BluRay.x264.AC3.it.srt" to FakeFile(size = 42_000L),
                "Movies/The Matrix (1999)/poster.jpg" to FakeFile(size = 50_000L),
                "Part1/Severance/Season 01/S01E01.mkv" to FakeFile(size = 2_000_000_000L),
                "Part2/Severance/Season 02/S02E01.mkv" to FakeFile(size = 2_500_000_000L),
            ),
        )
        val storage = mutableMapOf<String, String>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            nowMs = { 1_700_000_000_000L },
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
                displayName = "Home NAS",
                customFolders = listOf(
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                    SmbFolderConfig("Part1", "Part1", ServerMediaKind.SERIES, selected = true),
                    SmbFolderConfig("Part2", "Part2", ServerMediaKind.SERIES, selected = true),
                ),
            )
        }
        installedConnectionIds += conn.id
        val session = ServerRepository.session(conn.id)!!

        // Trigger initial index across all 3 libraries
        val moviePage = provider.libraryPage(session, conn.libraries[0], start = 0, limit = 10)
        val s1Page = provider.libraryPage(session, conn.libraries[1], start = 0, limit = 10)
        provider.libraryPage(session, conn.libraries[2], start = 0, limit = 10)

        val movieRef = ServerItemRef.parse(moviePage.items.single().preview.id)!!
        val movieDetails = assertNotNull(provider.fileDetails(session, movieRef.itemId))
        assertEquals("Home NAS", movieDetails.serverName)
        assertEquals("SMB", movieDetails.providerName)
        assertEquals("The Matrix", movieDetails.parsedTitle)
        assertEquals(1999, movieDetails.parsedYear)
        assertEquals(listOf("Movies/The Matrix (1999)"), movieDetails.folderPaths)
        assertEquals(1, movieDetails.files.size)
        assertEquals("The.Matrix.1999.1080p.BluRay.x264.AC3.mkv", movieDetails.files.single().fileName)
        assertEquals(8_589_934_592L, movieDetails.files.single().sizeBytes)
        assertTrue(movieDetails.files.single().sidecarSubtitles.any { "Italian" in it })
        assertTrue(movieDetails.localArtworkPaths.any { "poster.jpg" in it })

        // Merged series across Part1 + Part2 returns both seasons; episode-scoped returns only S02E01
        val seriesRef = ServerItemRef.parse(s1Page.items.single().preview.id)!!
        val mergedSeries = assertNotNull(provider.fileDetails(session, seriesRef.itemId))
        assertEquals(listOf(1 to 1, 2 to 1), mergedSeries.files.map { it.season to it.episode })
        assertEquals(listOf("Part1/Severance/Season 01", "Part2/Severance/Season 02"), mergedSeries.folderPaths)

        val episodeScoped = assertNotNull(provider.fileDetails(session, seriesRef.itemId, season = 2, episode = 1))
        assertEquals(1, episodeScoped.files.size)
        assertEquals("S02E01.mkv", episodeScoped.files.single().fileName)

        // Plain-text report formatting + size/IDs/download formatting
        val report = formatMediaFileDetailsReport(listOf(movieDetails, episodeScoped))
        assertTrue("Title: The Matrix" in report)
        assertTrue("Path: Movies/The Matrix (1999)/The.Matrix.1999.1080p.BluRay.x264.AC3.mkv" in report)
        assertTrue("8.0 GB (8,589,934,592 bytes)" in report)
        assertTrue("S02E01 S02E01.mkv" in report)
        assertEquals("TMDB:603 · IMDb:tt0133093", formatExternalIdsSummary(TrackingExternalIds(tmdb = 603L, imdb = "tt0133093")))
        assertEquals("1.0 KB (1,024 bytes)", formatFileSizeWithBytes(1024L))

        val downloadDetails = downloadItemToFileDetails(
            DownloadItem(
                id = "dl-1",
                contentType = "movie",
                parentMetaId = "tt0133093",
                parentMetaType = "movie",
                videoId = "tt0133093",
                title = "The Matrix",
                poster = null,
                background = null,
                logo = null,
                seasonNumber = null,
                episodeNumber = null,
                episodeTitle = null,
                episodeThumbnail = null,
                sourceUrl = "https://example.com/matrix.mkv",
                fileName = "The.Matrix.mkv",
                localFileUri = "/downloads/Movies/The.Matrix.mkv",
                providerName = "SMB",
                streamTitle = "1080p BluRay",
                streamSubtitle = "AC3 5.1",
                status = DownloadStatus.Completed,
                downloadedBytes = 2_000_000_000L,
                totalBytes = 2_000_000_000L,
                createdAtEpochMs = 1_700_000_000_000L,
                updatedAtEpochMs = 1_700_000_000_000L,
            ),
        )
        assertEquals("Download", downloadDetails.providerName)
        assertEquals(listOf("/downloads/Movies"), downloadDetails.folderPaths)
        assertEquals("The.Matrix.mkv", downloadDetails.files.single().fileName)
        assertTrue(downloadDetails.note.orEmpty().contains("Completed"))
    }

    private data class FakeFile(
        val size: Long = 1024L,
        val modifiedMs: Long = 1_700_000_000_000L,
        val text: String? = null,
    )

    private class FakeSmbTransport(
        val files: LinkedHashMap<String, FakeFile>,
        val filesByHost: Map<String, LinkedHashMap<String, FakeFile>> = emptyMap(),
    ) : SmbTransport {
        private fun filesFor(location: SmbLocation): Map<String, FakeFile> =
            filesByHost[location.host] ?: files

        override val isSupported: Boolean = true
        var listCalls: Int = 0
        val activeStreams = mutableMapOf<String, String>()
        private var tokenSeq = 0

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck(serverName = location.defaultDisplayName)

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> {
            listCalls++
            val prefix = normalizeSmbRelativePath(relativePath)
            val prefixSlash = if (prefix.isEmpty()) "" else "$prefix/"
            val dirs = linkedSetOf<String>()
            val entries = mutableListOf<SmbFileEntry>()

            for ((path, file) in filesFor(location)) {
                if (prefixSlash.isNotEmpty() && !path.startsWith(prefixSlash)) continue
                val remainder = path.removePrefix(prefixSlash)
                val slash = remainder.indexOf('/')
                if (slash < 0) {
                    entries += SmbFileEntry(
                        relativePath = path,
                        name = remainder,
                        isDirectory = false,
                        sizeBytes = file.size,
                        lastModifiedEpochMs = file.modifiedMs,
                    )
                } else {
                    dirs += remainder.substring(0, slash)
                }
            }

            dirs.forEach { dirName ->
                val rel = if (prefix.isEmpty()) dirName else "$prefix/$dirName"
                entries += SmbFileEntry(rel, dirName, isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L)
            }
            return entries
        }

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int,
        ): String? = filesFor(location)[normalizeSmbRelativePath(relativePath)]?.text

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle {
            val token = "tok-${++tokenSeq}-$connectionId"
            activeStreams[token] = connectionId
            return SmbStreamHandle(token, "http://127.0.0.1:49152/smb/$token/$fileName")
        }

        override fun releaseStream(token: String) {
            activeStreams.remove(token)
        }

        override fun releaseConnectionStreams(connectionId: String) {
            activeStreams.entries.removeAll { it.value == connectionId }
        }
    }

    private fun mockTmdbResponse(url: String): String = when {
        "movie/603" in url -> """
            {
              "id": 603,
              "title": "The Matrix",
              "original_title": "The Matrix",
              "overview": "Set in the 22nd century, The Matrix tells the story of a computer hacker.",
              "release_date": "1999-03-31",
              "runtime": 136,
              "vote_average": 8.2,
              "poster_path": "/matrix.jpg",
              "backdrop_path": "/matrix_bg.jpg",
              "genres": [{"name": "Action"}, {"name": "Science Fiction"}],
              "external_ids": {"imdb_id": "tt0133093"},
              "credits": {
                "cast": [{"name": "Keanu Reeves", "character": "Neo", "order": 0}],
                "crew": [{"name": "Lana Wachowski", "job": "Director", "department": "Directing"}]
              }
            }
        """.trimIndent()
        "search/movie" in url && "Inception" in url -> """
            {"results": [{"id": 27205, "title": "Inception", "release_date": "2010-07-15", "popularity": 95.0}]}
        """.trimIndent()
        "movie/27205" in url -> """
            {
              "id": 27205,
              "title": "Inception",
              "release_date": "2010-07-15",
              "runtime": 148,
              "vote_average": 8.4,
              "poster_path": "/inception.jpg",
              "external_ids": {"imdb_id": "tt1375666"}
            }
        """.trimIndent()
        "search/movie" in url && "Interstellar" in url -> """
            {"results": [{"id": 157336, "title": "Interstellar", "release_date": "2014-11-05", "popularity": 120.0}]}
        """.trimIndent()
        "movie/157336" in url -> """
            {
              "id": 157336,
              "title": "Interstellar",
              "release_date": "2014-11-05",
              "runtime": 169,
              "vote_average": 8.4,
              "poster_path": "/interstellar.jpg",
              "external_ids": {"imdb_id": "tt0816692"}
            }
        """.trimIndent()
        "tv/1396/season/1" in url -> """
            {
              "episodes": [
                {"episode_number": 1, "name": "Pilot", "overview": "Walter White turns 50.", "air_date": "2008-01-20", "still_path": "/bb_s1e1.jpg", "runtime": 58, "vote_average": 8.3},
                {"episode_number": 3, "name": "...And the Bag's in the River", "air_date": "2008-02-10"}
              ]
            }
        """.trimIndent()
        "tv/1396/season/0" in url -> """{"episodes": []}"""
        "tv/1396" in url -> """
            {
              "id": 1396,
              "name": "Breaking Bad",
              "first_air_date": "2008-01-20",
              "last_air_date": "2013-09-29",
              "status": "Ended",
              "vote_average": 8.9,
              "poster_path": "/bb.jpg",
              "external_ids": {"imdb_id": "tt0903747", "tvdb_id": 81189}
            }
        """.trimIndent()
        else -> """{"results": []}"""
    }
}
