package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.tailscale.NuvioTailnetHostServer
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbStorageSidecarAndTailnetTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @AfterTest
    fun tearDown() {
        SmbIndexStorage.initializeForDirectory(null)
    }

    @Test
    fun `catalogVersion reads summary sidecar without decoding full SMB index file`() {
        val tempDir = Files.createTempDirectory("smb-sidecar-test")
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val connId = "conn-sidecar-1"
            // Write a valid tiny summary sidecar, AND a deliberately malformed full index file:
            // if catalogVersion() touched the full index file, it would fail or delete it!
            val sidecar = SmbIndexSummarySidecar(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 1_712_345_678_000L,
                movieCount = 42,
                seriesCount = 7,
                episodeCount = 120,
                fileCount = 162,
                libraryIds = listOf("Movies", "TV"),
            )
            SmbIndexStorage.writeSummary(connId, sidecar, json)
            val fullFile = tempDir.resolve("$connId.json")
            Files.writeString(fullFile, "{ invalid json that must not be parsed during catalogVersion }")

            val provider = SmbProvider(transport = UnsupportedTestTransport)
            val version = provider.catalogVersion(connId)

            assertEquals(1_712_345_678_000L, version)
            assertTrue(Files.isRegularFile(fullFile), "catalogVersion must NOT touch or delete full index file")
            val summary = assertNotNull(provider.indexSummary(connId))
            assertEquals(42, summary.movieCount)
            assertEquals(162, summary.fileCount)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `tailnet host server excludes browseOnly folders from manifest and rejects library page with 404`() {
        val conn = ServerConnection(
            id = "c-smb-tailnet",
            providerId = SmbProvider.ID,
            name = "NAS",
            address = "smb://nas/Media",
            remoteServerId = "nas:445/media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k1",
            libraries = listOf(
                ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true, browseOnly = false),
                ServerLibrary("Temp", "Temp Files", ServerMediaKind.MIXED, selected = true, browseOnly = true),
            ),
            enabled = true,
        )
        var ensureIndexedCalledFor: String? = null
        val server = NuvioTailnetHostServer(
            enabledSmbConnectionsProvider = { listOf(conn) },
            smbIndexProvider = { null },
            smbEnsureLibraryIndexed = { _, libId ->
                ensureIndexedCalledFor = libId
                null
            },
            localNodeIdProvider = { "node-1" },
            localHostnameProvider = { "host-1" },
        )
        try {
            val port = server.ensureStarted()

            // Manifest must list Movies and NOT Temp
            val manifestConn = URL("http://127.0.0.1:$port/v1/tailnet/manifest").openConnection() as HttpURLConnection
            assertEquals(200, manifestConn.responseCode)
            val manifestBody = manifestConn.inputStream.bufferedReader().readText()
            assertTrue("Movies" in manifestBody)
            assertFalse("Temp" in manifestBody, "browseOnly folder must not appear in Tailnet manifest")

            // Direct request to browseOnly library page must be rejected with 404 without calling ensureIndexed
            val browseOnlyConn = URL(
                "http://127.0.0.1:$port/v1/tailnet/library?connectionId=c-smb-tailnet&libraryId=Temp",
            ).openConnection() as HttpURLConnection
            assertEquals(404, browseOnlyConn.responseCode)
            assertNull(ensureIndexedCalledFor, "browseOnly folder must never trigger indexing via Tailnet")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `nfo cache spills to sidecar and tailnet manifest reads summary counts without decoding full index`() {
        val tempDir = Files.createTempDirectory("smb-nfo-tailnet-test")
        try {
            SmbIndexStorage.initializeForDirectory(tempDir)
            val connId = "conn-nfo-1"
            val nfoMap = mapOf(
                "Movies" to mapOf(
                    "Movies/Dune/Dune.nfo" to ParsedNfoMetadata(title = "Dune", year = 2021, overview = "Arrakis"),
                ),
            )
            SmbIndexStorage.writeNfoCache(connId, nfoMap, json)
            val readBack = SmbIndexStorage.readNfoCache(connId, json)
            assertEquals("Dune", readBack["Movies"]?.get("Movies/Dune/Dune.nfo")?.title)

            // Write summary sidecar with per-library item counts + malformed full JSON that must NOT be decoded
            val sidecar = SmbIndexSummarySidecar(
                version = SMB_INDEX_VERSION,
                indexedAtEpochMs = 1_720_000_000_000L,
                movieCount = 25,
                seriesCount = 4,
                episodeCount = 40,
                fileCount = 65,
                libraryIds = listOf("Movies", "TV"),
                libraryItemCounts = mapOf("Movies" to 25, "TV" to 4),
            )
            SmbIndexStorage.writeSummary(connId, sidecar, json)
            Files.writeString(tempDir.resolve("$connId.json"), "{ corrupted full index must not be read by manifest }")

            val provider = SmbProvider(transport = UnsupportedTestTransport)
            val meta = assertNotNull(provider.manifestMetadataWithoutDiskDecode(connId))
            assertEquals(1_720_000_000_000L, meta.first)
            assertEquals(25, meta.second["Movies"])
            assertEquals(4, meta.second["TV"])

            // Clearing connection removes NFO sidecar cleanly too
            SmbIndexStorage.write(connId, null)
            assertTrue(SmbIndexStorage.readNfoCache(connId, json).isEmpty())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private object UnsupportedTestTransport : SmbTransport {
        override val isSupported: Boolean = false
        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            error("unused")
        override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> =
            emptyList()
        override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int): String? =
            null
        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = error("unused")
        override fun releaseStream(token: String) = Unit
        override fun releaseConnectionStreams(connectionId: String) = Unit
    }
}
