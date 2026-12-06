package com.nuvio.app.features.backup

import com.nuvio.app.core.sync.mariadb.MariaDbAddonEntryDto
import com.nuvio.app.features.favorites.FavoriteItem
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.tailscale.TAILNET_PEER_PROVIDER_ID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NuvioBackupServiceTest {

    @Test
    fun `export excludes tailnet peers, sanitizes loopback art URLs, and respects includeCredentials`() {
        val smbConn = ServerConnection(
            id = "c-smb-old",
            providerId = SmbProvider.ID,
            name = "NAS Movies",
            address = "smb://192.168.1.10/Media",
            remoteServerId = "192.168.1.10:445/media",
            remoteUserId = "admin",
            userName = "admin",
            credentialRef = "k1",
            libraries = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
        )
        val tailnetConn = ServerConnection(
            id = "t-peer-1",
            providerId = TAILNET_PEER_PROVIDER_ID,
            name = "Tailscale · LivingRoom",
            address = "tailnet://100.64.0.2:47891",
            remoteServerId = "tailnet:node1",
            remoteUserId = "tailnet",
            userName = "LivingRoom",
            credentialRef = "k2",
        )
        val smbLibItem = LibraryItem(
            id = ServerItemRef("c-smb-old", "m-1").encode(),
            type = "movie",
            name = "Dune",
            poster = "http://127.0.0.1:45123/smb/abcdef/poster.jpg",
            tmdbId = 438631,
            savedAtEpochMs = 100L,
        )
        val tailnetLibItem = LibraryItem(
            id = ServerItemRef("t-peer-1", "c1|m-2").encode(),
            type = "movie",
            name = "Remote Tailnet Film",
            savedAtEpochMs = 150L,
        )
        val addonLibItem = LibraryItem(
            id = "tt0133093",
            type = "movie",
            name = "The Matrix",
            poster = "https://image.tmdb.org/t/p/w500/matrix.jpg",
            savedAtEpochMs = 200L,
        )
        val favItem = FavoriteItem(
            id = ServerItemRef("c-smb-old", "m-1").encode(),
            type = "movie",
            name = "Dune",
            poster = "http://127.0.0.1:45123/smb/abcdef/poster.jpg",
            tmdbId = 438631,
            favoritedAtEpochMs = 300L,
        )

        val noCredsPayload = NuvioBackupService.buildExportPayload(
            options = BackupExportOptions(includeCredentials = false),
            profileId = 1,
            nowEpochMs = 5_000L,
            libraryItemsProvider = { listOf(smbLibItem, tailnetLibItem, addonLibItem) },
            favoritesProvider = { listOf(favItem) },
            connectionsProvider = { listOf(smbConn, tailnetConn) },
            tokenProvider = { if (it == "c-smb-old") """{"username":"admin","password":"secret"}""" else null },
            addonsProvider = { listOf(MariaDbAddonEntryDto("https://addon.example/manifest.json", "Addon", true, 0)) },
        )

        assertEquals(1, noCredsPayload.serversCount)
        val exportedServer = noCredsPayload.mediaServers!!.single()
        assertEquals("c-smb-old", exportedServer.originalConnectionId)
        assertNull(exportedServer.token)
        assertFalse(noCredsPayload.includesCredentials)
        assertEquals(2, noCredsPayload.libraryCount, "Tailnet peer items must be excluded from backup")
        assertNull(noCredsPayload.libraryItems!!.first { it.name == "Dune" }.poster, "Ephemeral loopback URL must be stripped")
        assertEquals("https://image.tmdb.org/t/p/w500/matrix.jpg", noCredsPayload.libraryItems!!.first { it.name == "The Matrix" }.poster)
        assertNull(noCredsPayload.favorites!!.single().poster)

        val withCredsPayload = NuvioBackupService.buildExportPayload(
            options = BackupExportOptions(includeCredentials = true),
            profileId = 1,
            nowEpochMs = 5_000L,
            libraryItemsProvider = { listOf(smbLibItem) },
            favoritesProvider = { listOf(favItem) },
            connectionsProvider = { listOf(smbConn) },
            tokenProvider = { """{"username":"admin","password":"secret"}""" },
            addonsProvider = { emptyList() },
        )
        assertTrue(withCredsPayload.includesCredentials)
        assertNotNull(withCredsPayload.mediaServers!!.single().token)

        // Codec round-trip, explicit version field & invalid JSON rejection
        val encoded = NuvioBackupCodec.encode(withCredsPayload)
        assertTrue("\"version\": 1" in encoded, "Exported backup JSON must explicitly include version field")
        val decoded = NuvioBackupCodec.decode(encoded)
        assertEquals(withCredsPayload, decoded)
        assertNull(NuvioBackupCodec.decode("not valid json"))
        assertNull(NuvioBackupCodec.decode("""{"version":99}"""))
    }

    @Test
    fun `import remaps srv1 connection IDs for library items and favorites and supports merge vs replace`() {
        val targetConnections = mutableListOf(
            ServerConnection(
                id = "c-local-existing",
                providerId = SmbProvider.ID,
                name = "NAS Movies (Local)",
                address = "smb://192.168.1.10/Media",
                remoteServerId = "192.168.1.10:445/media",
                remoteUserId = "admin",
                userName = "admin",
                credentialRef = "k-local",
            ),
        )
        val targetTokens = mutableMapOf("c-local-existing" to "existing-secret-token")
        var importedLibrary: List<LibraryItem> = emptyList()
        var importedLibraryReplace = false
        var importedFavorites: List<FavoriteItem> = emptyList()
        var importedFavoritesReplace = false
        var currentAddons = listOf(
            MariaDbAddonEntryDto("https://existing.example/manifest.json", "Existing", true, 0),
        )

        val backup = NuvioBackupPayload(
            version = 1,
            exportedAtEpochMs = 10_000L,
            includesCredentials = false,
            mediaServers = listOf(
                NuvioBackupServerEntry(
                    originalConnectionId = "c-source-device",
                    providerId = SmbProvider.ID,
                    name = "NAS Movies",
                    address = "smb://192.168.1.10/Media",
                    remoteServerId = "192.168.1.10:445/media",
                    remoteUserId = "admin",
                    userName = "admin",
                    libraries = listOf(ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)),
                    token = null,
                ),
            ),
            libraryItems = listOf(
                LibraryItem(
                    id = ServerItemRef("c-source-device", "m-42").encode(),
                    type = "movie",
                    name = "Interstellar",
                    savedAtEpochMs = 5_000L,
                ),
                LibraryItem(
                    id = "tt0816692",
                    type = "movie",
                    name = "Interstellar (Addon)",
                    savedAtEpochMs = 5_000L,
                ),
            ),
            favorites = listOf(
                FavoriteItem(
                    id = ServerItemRef("c-source-device", "m-42").encode(),
                    type = "movie",
                    name = "Interstellar",
                    favoritedAtEpochMs = 6_000L,
                ),
            ),
            addons = listOf(
                NuvioBackupAddonEntry("https://imported.example/manifest.json", "Imported", true, 0),
            ),
        )

        // 1. MERGE mode: remaps c-source-device -> c-local-existing, keeps existing token, merges addons!
        val mergeSummary = NuvioBackupService.applyImportPayload(
            payload = backup,
            mode = BackupImportMode.MERGE,
            profileId = 1,
            connectionsProvider = { targetConnections.toList() },
            tokenProvider = { targetTokens[it] },
            storeServer = { conn, token ->
                targetConnections.removeAll { it.id == conn.id }
                targetConnections += conn
                targetTokens[conn.id] = token
            },
            removeServer = { id -> targetConnections.removeAll { it.id == id } },
            importLibrary = { items, replace, _ ->
                importedLibrary = items
                importedLibraryReplace = replace
                items.size
            },
            importFavorites = { items, replace, _ ->
                importedFavorites = items
                importedFavoritesReplace = replace
                items.size
            },
            existingAddonsProvider = { currentAddons },
            applyAddons = { _, addons -> currentAddons = addons },
            notifyServersUpdated = {},
        )

        assertEquals("c-local-existing", mergeSummary.remappedConnectionIds["c-source-device"])
        assertEquals("existing-secret-token", targetTokens["c-local-existing"], "Existing credential must be kept when backup omitted credentials")
        assertFalse(importedLibraryReplace)
        assertFalse(importedFavoritesReplace)
        assertEquals(
            ServerItemRef("c-local-existing", "m-42").encode(),
            importedLibrary.first { it.name == "Interstellar" }.id,
        )
        assertEquals("tt0816692", importedLibrary.first { it.name == "Interstellar (Addon)" }.id)
        assertEquals(
            ServerItemRef("c-local-existing", "m-42").encode(),
            importedFavorites.single().id,
        )
        assertEquals(
            listOf("https://existing.example/manifest.json", "https://imported.example/manifest.json"),
            currentAddons.map { it.manifestUrl },
        )

        // 2. REPLACE mode: removes old servers & replaces addons/library/favorites
        val replaceSummary = NuvioBackupService.applyImportPayload(
            payload = backup,
            mode = BackupImportMode.REPLACE,
            profileId = 1,
            connectionsProvider = { targetConnections.toList() },
            tokenProvider = { targetTokens[it] },
            storeServer = { conn, token ->
                targetConnections.removeAll { it.id == conn.id }
                targetConnections += conn
                targetTokens[conn.id] = token
            },
            removeServer = { id -> targetConnections.removeAll { it.id == id } },
            importLibrary = { items, replace, _ ->
                importedLibrary = items
                importedLibraryReplace = replace
                items.size
            },
            importFavorites = { items, replace, _ ->
                importedFavorites = items
                importedFavoritesReplace = replace
                items.size
            },
            existingAddonsProvider = { currentAddons },
            applyAddons = { _, addons -> currentAddons = addons },
            notifyServersUpdated = {},
        )

        assertTrue(importedLibraryReplace)
        assertTrue(importedFavoritesReplace)
        assertEquals(1, replaceSummary.serversImported)
        assertEquals(
            "existing-secret-token",
            targetTokens[targetConnections.single().id],
            "Replace import without credentials must still preserve existing local credential for matching server",
        )
        assertEquals(listOf("https://imported.example/manifest.json"), currentAddons.map { it.manifestUrl })
    }
}
