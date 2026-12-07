package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.backup.BackupExportOptions
import com.nuvio.app.features.backup.BackupImportMode
import com.nuvio.app.features.backup.NuvioBackupCodec
import com.nuvio.app.features.backup.NuvioBackupService
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryLocalState
import com.nuvio.app.features.library.updateAllLibrarySources
import com.nuvio.app.features.servers.ServerCatalog
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPlayback
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.settings.applySmbFolderUpdate
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbHardeningAndBrowseOnlyTest {

    private val installedConnectionIds = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        installedConnectionIds.forEach { ServerRepository.remove(it) }
        installedConnectionIds.clear()
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        if (SmbPlatformBackend.isSupported) {
            ServerProviders.registered += SmbProvider.shared
        }
    }

    private class MockSmbTransport(
        val files: LinkedHashMap<String, MockFile>,
    ) : SmbTransport {
        data class MockFile(
            val size: Long = 1_000_000_000L,
            val mtime: Long = 1_700_000_000_000L,
            val text: String? = null,
        )

        var listCalls = 0
        var listedPaths = mutableListOf<String>()
        var readTextCalls = 0
        var failAllLists: ServerFailure? = null
        val activeStreams = mutableSetOf<String>()
        private var tokenSeq = 0

        override val isSupported: Boolean = true

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            SmbConnectionCheck(serverName = location.defaultDisplayName)

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> {
            failAllLists?.let { throw ServerException(it, "Simulated $it") }
            listCalls++
            val normDir = normalizeSmbRelativePath(relativePath)
            listedPaths += normDir
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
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
        ): SmbStreamHandle {
            val token = "tok-${++tokenSeq}"
            activeStreams += token
            return SmbStreamHandle(token = token, url = "http://127.0.0.1:45678/smb/$token/$fileName")
        }

        override fun releaseStream(token: String) {
            activeStreams.remove(token)
        }

        override fun releaseConnectionStreams(connectionId: String) {
            activeStreams.clear()
        }
    }

    @Test
    fun `iterative walk respects excludedPaths and slims nfoCache without losing metadata`() = runTest {
        val heavyNfo = """
            <movie>
              <title>The Matrix</title>
              <year>1999</year>
              <plot>A very long plot description that should NOT be duplicated inside nfoCache.</plot>
              <genre>Sci-Fi</genre>
              <director>Lana Wachowski</director>
              <actor><name>Keanu Reeves</name><role>Neo</role><thumb>https://img/keanu.jpg</thumb></actor>
              <uniqueid type="imdb">tt0133093</uniqueid>
              <uniqueid type="tmdb">603</uniqueid>
            </movie>
        """.trimIndent()
        val files = linkedMapOf(
            "Movies/Matrix/The.Matrix.1999.1080p.mkv" to MockSmbTransport.MockFile(size = 8_000_000_000L),
            "Movies/Matrix/movie.nfo" to MockSmbTransport.MockFile(size = heavyNfo.length.toLong(), text = heavyNfo),
            "Movies/TempBookshelf/Unsorted.Clip.2024.mkv" to MockSmbTransport.MockFile(size = 2_000_000_000L),
            "Movies/TempBookshelf/Nested/Another.Clip.mkv" to MockSmbTransport.MockFile(size = 2_000_000_000L),
        )
        val transport = MockSmbTransport(files)
        val indexer = SmbIndexer(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            nowMs = { 10_000L },
        )
        val location = SmbLocation(host = "nas.local", share = "Share")
        val creds = SmbCredentials(guest = true)
        val lib = ServerLibrary(id = "Movies", name = "Movies", kind = ServerMediaKind.MOVIE, selected = true)

        val indexed = indexer.indexLibrary(
            connectionId = "c1",
            location = location,
            credentials = creds,
            library = lib,
            previous = null,
            excludedPaths = setOf("Movies/TempBookshelf"),
        )

        // Browse-only child folder must NEVER be walked or indexed
        assertEquals(listOf("The Matrix"), indexed.movies.map { it.displayTitle })
        assertTrue(transport.listedPaths.none { it.startsWith("Movies/TempBookshelf") })

        // Movie itself retains full NFO metadata, while nfoCache is slimmed (no plot/cast/genres)
        val movie = indexed.movies.single()
        assertEquals("A very long plot description that should NOT be duplicated inside nfoCache.", movie.metadata.overview)
        assertEquals(1, movie.metadata.cast.size)

        val cachedNfo = assertNotNull(indexed.nfoCache["Movies/Matrix/movie.nfo"])
        assertEquals("The Matrix", cachedNfo.title)
        assertEquals("tt0133093", cachedNfo.externalIds.imdb)
        assertNull(cachedNfo.overview, "nfoCache must strip overview bloat")
        assertTrue(cachedNfo.cast.isEmpty(), "nfoCache must strip cast bloat")
        assertTrue(cachedNfo.genres.isEmpty(), "nfoCache must strip genres bloat")

        // Incremental re-scan with unchanged NFO: 0 SMB NFO re-reads AND movie keeps its overview & cast!
        files["Movies/Inception/Inception.2010.1080p.mkv"] = MockSmbTransport.MockFile(size = 6_000_000_000L)
        val second = indexer.indexLibrary(
            connectionId = "c1",
            location = location,
            credentials = creds,
            library = lib,
            previous = indexed,
            excludedPaths = setOf("Movies/TempBookshelf"),
        )
        assertEquals(1, transport.readTextCalls, "Unchanged NFO must not be re-read")
        val matrixAfter = second.movies.first { it.externalIds.imdb == "tt0133093" }
        assertEquals("A very long plot description that should NOT be duplicated inside nfoCache.", matrixAfter.metadata.overview)
        assertEquals(1, matrixAfter.metadata.cast.size)
    }

    @Test
    fun `cleanStaleData prunes deleted files without NFO or TMDB re-scan and preserves cache when offline`() = runTest {
        val nfo = "<movie><title>The Matrix</title><year>1999</year><uniqueid type=\"imdb\">tt0133093</uniqueid></movie>"
        val files = linkedMapOf(
            "Movies/Matrix/The.Matrix.1999.1080p.mkv" to MockSmbTransport.MockFile(size = 8_000_000_000L),
            "Movies/Matrix/movie.nfo" to MockSmbTransport.MockFile(size = nfo.length.toLong(), text = nfo),
            "Movies/Inception/Inception.2010.1080p.mkv" to MockSmbTransport.MockFile(size = 7_000_000_000L),
        )
        val transport = MockSmbTransport(files)
        val storage = mutableMapOf<String, String>()
        val savedByConn = mutableMapOf<String, List<LibraryItem>>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            syncSavedItems = { cid, items -> savedByConn[cid] = items },
            removeSavedItems = { cid -> savedByConn.remove(cid) },
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        val conn = ServerRepository.connect(provider) {
            provider.signIn(
                address = "smb://nas.local/Cinema",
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
        assertEquals(2, savedByConn[conn.id]?.size)

        val nfoReadsBeforeClean = transport.readTextCalls
        // Delete Inception and run cleanStaleData: must NOT re-read movie.nfo!
        files.remove("Movies/Inception/Inception.2010.1080p.mkv")
        provider.cleanStaleData(listOf(conn))

        assertEquals(nfoReadsBeforeClean, transport.readTextCalls, "Clean must NOT re-read NFO files")
        assertEquals(listOf("The Matrix"), savedByConn[conn.id]?.map { it.name })

        // Simulate share going offline during Clean: valid cached items must be preserved!
        transport.failAllLists = ServerFailure.UNREACHABLE
        provider.cleanStaleData(listOf(conn))
        assertEquals(listOf("The Matrix"), savedByConn[conn.id]?.map { it.name })
    }

    @Test
    fun `browseOnly folder is excluded from indexing, Home, Saved, and supports on-demand browse and direct playback`() = runTest {
        val files = linkedMapOf(
            "Movies/Matrix.1999.1080p.mkv" to MockSmbTransport.MockFile(size = 8_000_000_000L),
            "Temp/Vacation/Beach.Trip.2025.4K.HDR.mkv" to MockSmbTransport.MockFile(size = 4_000_000_000L),
            "Temp/Vacation/Subs/Beach.Trip.2025.4K.HDR.en.srt" to MockSmbTransport.MockFile(size = 40_000L),
            "Temp/QuickClip.1080p.mp4" to MockSmbTransport.MockFile(size = 500_000_000L),
        )
        val transport = MockSmbTransport(files)
        val storage = mutableMapOf<String, String>()
        val savedByConn = mutableMapOf<String, List<LibraryItem>>()
        val provider = SmbProvider(
            transport = transport,
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = storage::get,
            indexStorageWrite = { k, v -> if (v == null) storage.remove(k) else storage[k] = v },
            indexStorageClear = storage::clear,
            syncSavedItems = { cid, items -> savedByConn[cid] = items },
            removeSavedItems = { cid -> savedByConn.remove(cid) },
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
                    SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true, browseOnly = false),
                    SmbFolderConfig("Temp", "Temp Files", ServerMediaKind.MIXED, selected = true, browseOnly = true),
                ),
                autoAddToSaved = true,
            )
        }
        installedConnectionIds += conn.id

        assertEquals(listOf("Movies"), conn.selectedLibraries.map { it.id })
        assertEquals(listOf("Temp"), conn.browseOnlyLibraries.map { it.id })
        assertTrue(ServerCatalog.libraries().none { it.library.id == "Temp" })
        assertTrue(ServerCatalog.homeDefinitions().none { it.catalogId == "Temp" })
        assertTrue(ServerCatalog.browseOnlyFolders().any { it.connection.id == conn.id && it.library.id == "Temp" })

        // Reindex only indexes Movies, never Temp!
        val summary = provider.reindex(conn.id)
        assertEquals(1, summary.movieCount)
        assertTrue(transport.listedPaths.none { it.startsWith("Temp") })
        assertEquals(listOf("Matrix"), savedByConn[conn.id]?.map { it.name })

        // On-demand browseDirectory lists ONLY "Temp" (not "Temp/Vacation" recursively!)
        transport.listedPaths.clear()
        val tempEntries = provider.browseDirectory(conn.id, "Temp")
        assertEquals(listOf("Temp"), transport.listedPaths)
        assertEquals(2, tempEntries.size)
        assertTrue(tempEntries[0].isDirectory)
        assertEquals("Vacation", tempEntries[0].name)
        assertFalse(tempEntries[1].isDirectory)
        assertEquals("QuickClip.1080p.mp4", tempEntries[1].name)

        // Enter Temp/Vacation and prepare direct playback -> attaches Subs/ sidecar subtitle and cleans up on stop
        val vacationEntries = provider.browseDirectory(conn.id, "Temp/Vacation")
        val beachVideo = vacationEntries.single { !it.isDirectory }
        assertEquals("4K", beachVideo.resolution)

        val playback = ServerPlayback.prepareDirectSmb(conn.id, beachVideo)
        assertTrue(playback.url.startsWith("http://127.0.0.1:"))
        assertEquals(1, playback.subtitles.size)
        assertEquals("en", playback.subtitles.single().language)
        assertEquals(2, transport.activeStreams.size)

        // Browse-only playback must short-circuit resume lookup & fallback (never calling details/indexing)
        assertNull(ServerPlayback.newerResumePositionMs(playback.url, null))
        assertNull(ServerPlayback.fallback(playback.url))

        // Stopping playback releases stream + subtitle tokens via report(STOP)
        ServerPlayback.stop(playback.url)

        // Switching the LAST indexed folder ("Movies") to browseOnly=true prunes cached index and zeroes summary!
        ServerRepository.setLibraryBrowseOnly(conn.id, "Movies", true)
        provider.onConnectionStateChanged(conn.id)
        val afterSwitchConn = assertNotNull(ServerRepository.connection(conn.id))
        assertTrue(afterSwitchConn.selectedLibraries.isEmpty())
        assertEquals(2, afterSwitchConn.browseOnlyLibraries.size)
        assertEquals(0, provider.indexSummary(conn.id)?.movieCount ?: 0)
        assertTrue(savedByConn[conn.id].isNullOrEmpty())

        // updateAllLibrarySources skips reindexSmb when all folders are browseOnly
        var reindexCalled = false
        updateAllLibrarySources(
            pullSaved = {},
            isCloudEnabled = { false },
            enabledServers = { listOf(afterSwitchConn) },
            refreshServerLibraries = {},
            reindexSmb = { reindexCalled = true },
            notifyServersUpdated = {},
        )
        assertFalse(reindexCalled, "updateAllLibrarySources must skip SMB reindex when no indexed folders exist")
    }

    @Test
    fun `applySmbFolderUpdate allows browseOnly child alongside indexed parent`() {
        val rootIndexed = SmbFolderConfig(path = "", name = "Share", kind = ServerMediaKind.MIXED, selected = true, browseOnly = false)
        val tempChild = SmbFolderConfig(path = "Temp", name = "Temp", kind = ServerMediaKind.MIXED, selected = true, browseOnly = true)

        val afterAddingTemp = applySmbFolderUpdate(listOf(rootIndexed), tempChild)
        assertTrue(afterAddingTemp.first { it.path == "" }.selected, "Indexed parent must stay selected")
        assertTrue(afterAddingTemp.first { it.path == "Temp" }.selected && afterAddingTemp.first { it.path == "Temp" }.browseOnly)

        val afterUpdatingParent = applySmbFolderUpdate(afterAddingTemp, rootIndexed)
        assertTrue(afterUpdatingParent.first { it.path == "Temp" }.selected, "Browse-only child must stay selected")
    }

    @Test
    fun `backup export and import preserves browseOnly flag on ServerLibrary`() {
        val conn = ServerConnection(
            id = "c1",
            providerId = SmbProvider.ID,
            name = "NAS",
            address = "smb://nas/Share",
            remoteServerId = "nas:445/share",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k1",
            libraries = listOf(
                ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true, browseOnly = false),
                ServerLibrary("Temp", "Temp", ServerMediaKind.MIXED, selected = true, browseOnly = true),
            ),
        )
        val exported = NuvioBackupService.buildExportPayload(
            options = BackupExportOptions(includeLibrary = false, includeFavorites = false, includeServers = true, includeAddons = false),
            connectionsProvider = { listOf(conn) },
            tokenProvider = { null },
        )
        val raw = NuvioBackupCodec.encode(exported)
        val decoded = assertNotNull(NuvioBackupCodec.decode(raw))

        val stored = mutableListOf<ServerConnection>()
        NuvioBackupService.applyImportPayload(
            payload = decoded,
            mode = BackupImportMode.REPLACE,
            connectionsProvider = { emptyList() },
            tokenProvider = { null },
            storeServer = { c, _ -> stored += c },
            removeServer = {},
            notifyServersUpdated = {},
        )

        val importedConn = stored.single()
        assertEquals(listOf("Movies"), importedConn.selectedLibraries.map { it.id })
        assertEquals(listOf("Temp"), importedConn.browseOnlyLibraries.map { it.id })
    }

    @Test
    fun `LibraryLocalState applyMariaDbItems skips persist when items are identical`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(1).snapshot.token
        val items = listOf(
            LibraryItem(id = "tt0133093", type = "movie", name = "The Matrix", savedAtEpochMs = 100L),
        )
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = items,
            deltaInitialized = true,
        )

        val unchanged = state.applyMariaDbItems(items)
        assertFalse(unchanged.needsPersist, "Identical MariaDB items must not trigger disk persist")

        val changed = state.applyMariaDbItems(
            items + LibraryItem(id = "tt1375666", type = "movie", name = "Inception", savedAtEpochMs = 200L),
        )
        assertTrue(changed.needsPersist, "New MariaDB item must trigger disk persist")
    }
}
