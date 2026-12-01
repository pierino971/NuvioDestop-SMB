package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.DiscoveredSmbServer
import com.nuvio.app.features.servers.smb.EmptySmbNetworkDiscovery
import com.nuvio.app.features.servers.smb.SmbConnectionCheck
import com.nuvio.app.features.servers.smb.SmbCredentials
import com.nuvio.app.features.servers.smb.SmbDiscoveredShare
import com.nuvio.app.features.servers.smb.SmbDiscoverySource
import com.nuvio.app.features.servers.smb.SmbFileEntry
import com.nuvio.app.features.servers.smb.SmbFolderConfig
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbMetadataEnricher
import com.nuvio.app.features.servers.smb.SmbNetworkDiscovery
import com.nuvio.app.features.servers.smb.SmbPlatformBackend
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.smb.SmbStreamHandle
import com.nuvio.app.features.servers.smb.SmbTransport
import com.nuvio.app.features.servers.tailscale.TailscaleConnectionState
import com.nuvio.app.features.servers.tailscale.TailscalePeer
import com.nuvio.app.features.servers.tailscale.TailscaleUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SmbSignInSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val createdConnections = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        createdConnections.forEach { ServerRepository.remove(it) }
        createdConnections.clear()
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        if (SmbPlatformBackend.isSupported) {
            ServerProviders.registered += SmbProvider.shared
        }
    }

    @Test
    fun walksThroughCredentialsDiscoverySubfolderBrowsingAndConnect() {
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                    SmbFileEntry("TV Shows", "TV Shows", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
                "Movies" to listOf(
                    SmbFileEntry("Movies/4K HDR", "4K HDR", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        var connected: ServerConnection? = null
        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {
                        connected = it
                        createdConnections += it.id
                    },
                    onDismiss = {},
                )
            }
        }

        // Step 1: Enter SMB address and display name, then Continue
        val fields = compose.onAllNodes(hasSetTextAction(), useUnmergedTree = true)
        fields[0].performTextInput("smb://192.168.1.99/Media")
        fields[1].performTextInput("Living Room NAS")
        compose.onNodeWithText("Continue").performClick()

        // Step 2: Discovered top-level folders appear
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Browse").fetchSemanticsNodes().size >= 2
        }
        compose.onAllNodesWithText("Movies")[0].assertIsDisplayed()
        compose.onAllNodesWithText("TV Shows")[0].assertIsDisplayed()

        // Browse into Movies subfolder via "Browse" button -> sees "4K HDR", then "Up" returns to root folders
        compose.onAllNodesWithText("Browse")[0].performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("4K HDR").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText("4K HDR")[0].assertIsDisplayed()
        compose.onNodeWithText("Up").performClick()

        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Browse").fetchSemanticsNodes().size >= 2
        }

        // Add to Saved automatically toggle is shown on Step 2 and defaults to ON
        compose.onNodeWithText("Add to Saved automatically").assertIsDisplayed()

        // Connect & index
        compose.onNodeWithText("Connect & index").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) { connected != null }

        val result = assertNotNull(connected)
        assertEquals("Living Room NAS", result.name)
        assertEquals("smb://192.168.1.99/Media", result.address)
        assertEquals(listOf("Movies", "TV Shows"), result.libraries.map { it.name })
        assertTrue(provider.isAutoAddToSavedEnabled(result.id))
    }

    @Test
    fun prefillsExistingConnectionNameDomainAndPreservesFolderConfigOnReconnect() {
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                    SmbFileEntry("Backups", "Backups", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
        )
        val existing = ServerConnection(
            id = "c-existing",
            providerId = SmbProvider.ID,
            name = "My Synology",
            address = "smb://10.0.0.8/Media",
            remoteServerId = "10.0.0.8:445/media",
            remoteUserId = "workgroup\\alice",
            userName = "WORKGROUP\\alice",
            credentialRef = "k-existing",
            libraries = listOf(
                ServerLibrary("Movies", "Movies", ServerMediaKind.MOVIE, selected = true),
                ServerLibrary("Backups", "Backups", ServerMediaKind.MIXED, selected = false),
            ),
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = existing.address,
                    initialUsername = existing.userName,
                    existingConnection = existing,
                    onConnected = {},
                    onDismiss = {},
                )
            }
        }

        // Prefilled display name, username, and split domain are visible
        compose.onNode(hasText("My Synology")).assertIsDisplayed()
        compose.onNode(hasText("alice")).assertIsDisplayed()
        compose.onNode(hasText("WORKGROUP")).assertIsDisplayed()

        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Backups").fetchSemanticsNodes().isNotEmpty()
        }
        // Only selected folder ("Movies") shows content-type chips; "Backups" preserved selected=false
        val autoChips = compose.onAllNodesWithText("Auto").fetchSemanticsNodes()
        assertTrue(autoChips.size == 1, "Expected only the 1 selected folder to display content-type chips, got ${autoChips.size}")
    }

    @Test
    fun shareRootBrowsingFormatsSubtitleStepsUpStackAndAutoDeselectsRootWhenSubfolderSelected() {
        val provider = fakeSmbProvider(
            dirs = mapOf(
                // Direct video at root forces auto-discovery to start with Share root (path = "")
                "" to listOf(
                    SmbFileEntry("Loose.Movie.2020.mkv", "Loose.Movie.2020.mkv", isDirectory = false, sizeBytes = 5_000_000_000L, lastModifiedEpochMs = 0L),
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                    SmbFileEntry("TV Shows", "TV Shows", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
                "Movies" to listOf(
                    SmbFileEntry("Movies/4K HDR", "4K HDR", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        var connected: ServerConnection? = null
        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "smb://192.168.1.99/Media",
                    initialUsername = "",
                    onConnected = {
                        connected = it
                        createdConnections += it.id
                    },
                    onDismiss = {},
                )
            }
        }

        // Step 1 -> Step 2 discovers Share root ("Media", path = "")
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Share root").fetchSemanticsNodes().isNotEmpty()
        }

        // Browse into Share root ("") -> subtitle MUST NOT have trailing slash, and shows Movies & TV Shows
        compose.onNodeWithText("Browse").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Movies").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("smb://192.168.1.99/Media").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("smb://192.168.1.99/Media/").fetchSemanticsNodes().isEmpty())

        // Browse deeper into Movies -> subtitle becomes smb://192.168.1.99/Media/Movies and shows 4K HDR
        compose.onAllNodesWithText("Browse")[0].performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("4K HDR").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("smb://192.168.1.99/Media/Movies").assertIsDisplayed()

        // Pressing "Up" from Movies MUST step up to browsePath="" (Movies & TV Shows), NOT jump to Share root overview
        compose.onNodeWithText("Up").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Movies").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("smb://192.168.1.99/Media").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("Share root").fetchSemanticsNodes().isEmpty())

        // Enable Movies switch -> must auto-deselect Share root!
        compose.onAllNodes(isToggleable())[0].performClick()
        compose.waitForIdle()

        // Press "Up" again -> returns to main folder list with Share root (OFF) and Movies (ON)
        compose.onNodeWithText("Up").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Share root").fetchSemanticsNodes().isNotEmpty()
        }
        // Only Movies is selected (1 set of content-type chips visible, not 2!)
        assertEquals(1, compose.onAllNodesWithText("Auto").fetchSemanticsNodes().size)

        // Connect & index -> only Movies is selected, Share root is deselected
        compose.onNodeWithText("Connect & index").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) { connected != null }
        val result = assertNotNull(connected)
        assertEquals(listOf("Movies"), result.selectedLibraries.map { it.id })
        assertFalse(result.libraries.first { it.id.isEmpty() }.selected)
    }

    @Test
    fun folderUpdateHelperPreventsRootAndAncestorDescendantOverlapAndFormatsBrowseSubtitle() {
        assertEquals("smb://nas/Media", smbBrowseSubtitle("smb://nas/Media", ""))
        assertEquals("smb://nas/Media", smbBrowseSubtitle("smb://nas/Media/", ""))
        assertEquals("smb://nas/Media/Movies", smbBrowseSubtitle("smb://nas/Media", "Movies"))
        assertEquals("smb://nas/Media/Movies/4K", smbBrowseSubtitle("smb://nas/Media/", "/Movies\\4K/"))

        val root = SmbFolderConfig("", "Media", ServerMediaKind.MIXED, selected = true)
        val movies = SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE, selected = true)
        val hdr = SmbFolderConfig("Movies/4K HDR", "4K HDR", ServerMediaKind.MOVIE, selected = true)
        val tv = SmbFolderConfig("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true)

        // Selecting Movies auto-deselects Share root
        val afterSubfolder = applySmbFolderUpdate(listOf(root), movies)
        assertEquals(listOf("Movies"), afterSubfolder.filter { it.selected }.map { it.path })
        assertFalse(afterSubfolder.first { it.path.isEmpty() }.selected)

        // Unnormalized paths (trailing slash / backslash) match and update cleanly without duplication
        val withTrailingSlash = applySmbFolderUpdate(
            listOf(SmbFolderConfig("Movies/", "Movies", ServerMediaKind.MOVIE, selected = true)),
            SmbFolderConfig("Movies\\4K HDR/", "4K HDR", ServerMediaKind.MOVIE, selected = true),
        )
        assertEquals(listOf("Movies/4K HDR"), withTrailingSlash.filter { it.selected }.map { it.path })
        assertEquals(2, withTrailingSlash.size)
        assertFalse(withTrailingSlash.first { it.path == "Movies" }.selected)

        // Adding TV Shows keeps Movies selected
        val withTv = applySmbFolderUpdate(afterSubfolder, tv)
        assertEquals(listOf("Movies", "TV Shows"), withTv.filter { it.selected }.map { it.path })

        // Selecting nested Movies/4K HDR auto-deselects parent Movies while keeping TV Shows selected
        val withNested = applySmbFolderUpdate(withTv, hdr)
        assertEquals(listOf("TV Shows", "Movies/4K HDR"), withNested.filter { it.selected }.map { it.path })

        // Re-enabling Share root auto-deselects all specific subfolders
        val backToRoot = applySmbFolderUpdate(withNested, root.copy(selected = true))
        assertEquals(listOf(""), backToRoot.filter { it.selected }.map { it.path })

        // Changing kind on a selected folder preserves its selection
        val kindChanged = applySmbFolderUpdate(withTv, movies.copy(kind = ServerMediaKind.MIXED))
        assertEquals(listOf("Movies", "TV Shows"), kindChanged.filter { it.selected }.map { it.path })
        assertEquals(ServerMediaKind.MIXED, kindChanged.first { it.path == "Movies" }.kind)
    }

    @Test
    fun autoDetectsNetworkServerFetchesSharesAndAdvancesToFolders() {
        val discovery = object : SmbNetworkDiscovery {
            override val isSupported: Boolean = true
            override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = flowOf(
                listOf(
                    DiscoveredSmbServer(
                        host = "192.168.1.50",
                        port = 445,
                        name = "AutoNAS",
                        sources = setOf(SmbDiscoverySource.MDNS),
                    ),
                ),
            )
        }
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
            shares = mapOf(
                "192.168.1.50:445" to listOf(
                    SmbDiscoveredShare("Media"),
                    SmbDiscoveredShare("Backups"),
                ),
            ),
            discovery = discovery,
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {},
                    onDismiss = {},
                )
            }
        }

        // Detected server appears automatically
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("AutoNAS").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("AutoNAS").performClick()

        // Shares are fetched and listed
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Media").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Media").performClick()
        compose.onNode(hasText("smb://192.168.1.50/Media")).assertIsDisplayed()

        // Continue advances to Step 2 folder selection
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Movies").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText("Movies")[0].assertIsDisplayed()
    }

    @Test
    fun listsOnlineTailscalePeersWhenConnectedAndAllowsShareDiscovery() {
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
            shares = mapOf(
                "100.101.2.3:445" to listOf(SmbDiscoveredShare("Media")),
            ),
        )
        val tailscaleFlow = MutableStateFlow(
            TailscaleUiState(
                isSupported = true,
                state = TailscaleConnectionState.CONNECTED,
                selfIp = "100.101.2.1",
                peers = listOf(
                    TailscalePeer(
                        hostName = "home-nas",
                        dnsName = "home-nas.tail.ts.net",
                        tailscaleIp = "100.101.2.3",
                        online = true,
                    ),
                ),
            ),
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {},
                    onDismiss = {},
                    tailscaleUiState = tailscaleFlow,
                )
            }
        }

        compose.onNodeWithText("home-nas").assertIsDisplayed()
        compose.onNodeWithText("Tailscale · 100.101.2.3").assertIsDisplayed()
        compose.onNodeWithText("home-nas").performClick()

        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Media").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Media").performClick()
        compose.onNode(hasText("smb://100.101.2.3/Media")).assertIsDisplayed()
    }

    @Test
    fun manualHostEntryShowsDiscoveredSharesEvenWhenNetworkDiscoveryIsUnsupported() {
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Films", "Films", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
            shares = mapOf(
                "192.168.1.88:445" to listOf(
                    SmbDiscoveredShare("Media"),
                    SmbDiscoveredShare("Downloads"),
                ),
            ),
            discovery = EmptySmbNetworkDiscovery,
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {},
                    onDismiss = {},
                )
            }
        }

        val fields = compose.onAllNodes(hasSetTextAction(), useUnmergedTree = true)
        fields[0].performTextInput("192.168.1.88")
        compose.onNodeWithText("Continue").performClick()

        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Media").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Media").performClick()
        compose.onNode(hasText("smb://192.168.1.88/Media")).assertIsDisplayed()

        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Films").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText("Films")[0].assertIsDisplayed()
    }

    @Test
    fun clickingSmbInMediaServersMenuOpensSmbSignInSheet() {
        val provider = fakeSmbProvider(
            dirs = mapOf("" to emptyList()),
            discovery = EmptySmbNetworkDiscovery,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        compose.setContent {
            NuvioTheme {
                LazyColumn {
                    mediaServersSettingsContent(
                        isTablet = true,
                        onServerClick = {},
                    )
                }
            }
        }

        compose.onNodeWithText("SMB").assertIsDisplayed().performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Connect to SMB share").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Connect to SMB share").assertIsDisplayed()
    }

    @Test
    fun editingHostClearsStaleSharesFindSharesWorksAndEmbeddedCredentialsArePreservedOnShareSelect() {
        var lastCreds: SmbCredentials? = null
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
                SmbConnectionCheck(serverName = location.defaultDisplayName)
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> {
                lastCreds = credentials
                return listOf(SmbFileEntry("Films", "Films", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L))
            }
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int) = null
            override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials): List<SmbDiscoveredShare> {
                lastCreds = credentials
                return when (host) {
                    "192.168.1.10" -> listOf(SmbDiscoveredShare("OldShare"))
                    "192.168.1.99" -> listOf(SmbDiscoveredShare("100% Movies"))
                    else -> emptyList()
                }
            }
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
            transport = transport,
            discoveryProvider = {
                object : SmbNetworkDiscovery {
                    override val isSupported: Boolean = true
                    override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = flowOf(
                        listOf(DiscoveredSmbServer("192.168.1.10", 445, "OldNAS", setOf(SmbDiscoverySource.LAN_SCAN))),
                    )
                }
            },
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {},
                    onDismiss = {},
                )
            }
        }

        // Select detected OldNAS -> OldShare loads
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("OldNAS").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("OldNAS").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("OldShare").fetchSemanticsNodes().isNotEmpty()
        }

        // Now manually replace address with a DIFFERENT host containing embedded credentials
        val fields = compose.onAllNodes(hasSetTextAction(), useUnmergedTree = true)
        fields[0].performTextReplacement("smb://alice:secret@192.168.1.99")
        compose.waitForIdle()

        // Stale OldShare MUST be cleared immediately
        assertTrue(compose.onAllNodesWithText("OldShare").fetchSemanticsNodes().isEmpty())

        // Tap inline "Find shares" -> fetches shares for 192.168.1.99 using embedded credentials
        compose.onNodeWithText("Find shares").assertIsDisplayed().performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("100% Movies").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("alice", lastCreds?.username)
        assertEquals("secret", lastCreds?.password)

        // Tap discovered share "100% Movies" -> preserves embedded credentials in fields & percent-escapes '%'
        compose.onNodeWithText("100% Movies").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("smb://192.168.1.99/100%25 Movies")).assertIsDisplayed()

        // Continue -> connects to "100% Movies" WITH alice:secret preserved!
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Films").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("alice", lastCreds?.username)
        assertEquals("secret", lastCreds?.password)
    }

    @Test
    fun assignsDistinctAutoDisplayNamePerSharePreservesCustomNameAndClearsOnHostChange() {
        val discovery = object : SmbNetworkDiscovery {
            override val isSupported: Boolean = true
            override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = flowOf(
                listOf(
                    DiscoveredSmbServer("192.168.1.50", 445, "MyNAS", setOf(SmbDiscoverySource.MDNS)),
                ),
            )
        }
        val provider = fakeSmbProvider(
            dirs = mapOf(
                "" to listOf(
                    SmbFileEntry("Movies", "Movies", isDirectory = true, sizeBytes = 0L, lastModifiedEpochMs = 0L),
                ),
            ),
            shares = mapOf(
                "192.168.1.50:445" to listOf(
                    SmbDiscoveredShare("Disk1"),
                    SmbDiscoveredShare("Disk2"),
                ),
            ),
            discovery = discovery,
        )
        ServerProviders.registered.removeAll { it.id == SmbProvider.ID }
        ServerProviders.registered += provider

        var connected: ServerConnection? = null
        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "",
                    initialUsername = "",
                    onConnected = {
                        connected = it
                        createdConnections += it.id
                    },
                    onDismiss = {},
                )
            }
        }

        // Select detected MyNAS -> shares Disk1 & Disk2 appear
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("MyNAS").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("MyNAS").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Disk1").fetchSemanticsNodes().isNotEmpty()
        }

        // Selecting Disk1 sets displayName to "MyNAS · Disk1"
        compose.onNodeWithText("Disk1").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("MyNAS · Disk1")).assertIsDisplayed()

        // Switching to Disk2 updates auto displayName to "MyNAS · Disk2"
        compose.onNodeWithText("Disk2").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("MyNAS · Disk2")).assertIsDisplayed()

        // Continuing & connecting persists the distinct share-qualified name "MyNAS · Disk2"
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Movies").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Connect & index").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) { connected != null }
        assertEquals("MyNAS · Disk2", connected?.name)
    }

    @Test
    fun cancellingWhileBusyAbortsHangingSmbOperationWithoutFreezing() {
        var operationCancelled = false
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
                SmbConnectionCheck(serverName = location.defaultDisplayName)
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String): List<SmbFileEntry> {
                try {
                    kotlinx.coroutines.awaitCancellation()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    operationCancelled = true
                    throw cancelled
                }
            }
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
            transport = transport,
            discoveryProvider = { EmptySmbNetworkDiscovery },
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )

        compose.setContent {
            NuvioTheme {
                SmbSignInSheet(
                    provider = provider,
                    initialAddress = "smb://192.168.1.99/HungShare",
                    initialUsername = "",
                    onConnected = {},
                    onDismiss = {},
                )
            }
        }

        // Start connecting (hangs indefinitely inside testConnection)
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().isNotEmpty()
        }

        // Tapping Cancel immediately aborts the hung operation and restores Continue
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            operationCancelled && compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(operationCancelled)
    }

    @Test
    fun shareableSmbConfigRoundTripsAndParsesSmbUrlsWithoutLeakingPasswordOnExport() {
        val original = SmbShareableConfig(
            address = "smb://100.77.0.10/Media",
            displayName = "Home NAS",
            username = "alice",
            password = "secret-password",
            domain = "WORKGROUP",
            autoAddToSaved = true,
            folders = listOf(SmbFolderConfig("TV Shows", "TV Shows", ServerMediaKind.SERIES, selected = true)),
        )
        val encoded = encodeSmbShareableConfig(original)
        assertFalse(encoded.contains("secret-password"))

        val decoded = assertNotNull(decodeSmbShareableConfig(encoded))
        assertEquals("smb://100.77.0.10/Media", decoded.address)
        assertEquals("Home NAS", decoded.displayName)
        assertEquals("alice", decoded.username)
        assertEquals("", decoded.password)
        assertEquals("WORKGROUP", decoded.domain)
        assertEquals(1, decoded.folders.size)

        val fromUrl = assertNotNull(decodeSmbShareableConfig("smb://WORKGROUP\\bob:pass@192.168.1.50/Movies"))
        assertEquals("smb://192.168.1.50/Movies", fromUrl.address)
        assertEquals("bob", fromUrl.username)
        assertEquals("pass", fromUrl.password)
        assertEquals("WORKGROUP", fromUrl.domain)

        assertNull(decodeSmbShareableConfig("not a valid smb config"))
    }

    private fun fakeSmbProvider(
        dirs: Map<String, List<SmbFileEntry>>,
        shares: Map<String, List<SmbDiscoveredShare>> = emptyMap(),
        discovery: SmbNetworkDiscovery = EmptySmbNetworkDiscovery,
    ): SmbProvider {
        val transport = object : SmbTransport {
            override val isSupported: Boolean = true
            override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials) =
                SmbConnectionCheck(serverName = location.defaultDisplayName)
            override suspend fun listDirectory(location: SmbLocation, credentials: SmbCredentials, relativePath: String) =
                dirs[relativePath].orEmpty()
            override suspend fun readTextFile(location: SmbLocation, credentials: SmbCredentials, relativePath: String, maxBytes: Int) = null
            override suspend fun listShares(host: String, port: Int, credentials: SmbCredentials) =
                shares["$host:$port"].orEmpty()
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
        return SmbProvider(
            transport = transport,
            discoveryProvider = { discovery },
            enricher = SmbMetadataEnricher(apiKeyProvider = { "" }),
            indexStorageRead = { null },
            indexStorageWrite = { _, _ -> },
            indexStorageClear = {},
        )
    }
}
