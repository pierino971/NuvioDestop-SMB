package com.nuvio.app.core.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.nuvio.app.AppScreenTab
import com.nuvio.app.RootTabHost
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.details.MetaScreenSettingsUiState
import com.nuvio.app.features.debrid.DebridSettings
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.components.HomeCatalogRowSection
import com.nuvio.app.features.mdblist.MdbListSettings
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsUiState
import com.nuvio.app.features.player.PlayerControlsShell
import com.nuvio.app.features.player.PlayerLayoutMetrics
import com.nuvio.app.features.player.PlayerOverlayScaffold
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.PlayerResizeMode
import com.nuvio.app.features.player.PlayerSidePanel
import com.nuvio.app.features.search.SearchRepository
import com.nuvio.app.features.search.SearchScreen
import com.nuvio.app.features.servers.FakeServerProvider
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSignIn
import com.nuvio.app.features.settings.AppIconSettingsState
import com.nuvio.app.features.settings.AppLanguage
import com.nuvio.app.features.settings.SettingsPage
import com.nuvio.app.features.settings.TabletSettingsScreen
import com.nuvio.app.features.settings.shouldRunSinglePaneSettingsPageSeed
import com.nuvio.app.features.simkl.SimklAuthUiState
import com.nuvio.app.features.tmdb.TmdbSettings
import com.nuvio.app.features.tracking.TrackingSettingsUiState
import com.nuvio.app.features.trakt.TraktAuthUiState
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesUiState
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import dev.chrisbanes.haze.rememberHazeState
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land")
class MilestoneBTvFocusAndNavigationTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = true
        ControllerManager.notifyNavigationInput()
        FocusPresence.hasAnyFocus = false
        TopBarFocus.hasFocus = false
    }

    @After
    fun tearDown() {
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = false
        PlatformVirtualKeyboard.delegate = null
        TopBarFocus.hasFocus = false
    }

    @Test
    fun topBarSwitchesTabsDirectlyOnFocusWithoutOkKeepsFocusAndDownEntersContentEntry() {
        var selectedTab by mutableStateOf(AppScreenTab.Home)
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    RootTabHost(
                        selectedTab = selectedTab,
                        active = true,
                        modifier = Modifier.fillMaxSize(),
                    ) { tab ->
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = 110.dp, start = 32.dp)
                                .nuvioContentEntry(),
                        ) {
                            // Distractor chrome button placed BEFORE the semantic ContentEntry target
                            Box(
                                modifier = Modifier
                                    .size(160.dp, 44.dp)
                                    .testTag("${tab.name}_chrome_icon")
                                    .clickable {},
                            ) {
                                Text("${tab.name} Chrome")
                            }
                            Box(
                                modifier = Modifier
                                    .size(220.dp, 52.dp)
                                    .testTag("${tab.name}_entry")
                                    .nuvioPrimaryContentEntry(priority = 1)
                                    .clickable {},
                            ) {
                                Text("${tab.name} Entry")
                            }
                        }
                    }

                    val navItems = listOf(
                        FloatingNavigationItem("Home", selectedTab == AppScreenTab.Home, { selectedTab = AppScreenTab.Home }, icon = Icons.Filled.Home),
                        FloatingNavigationItem("Search", selectedTab == AppScreenTab.Search, { selectedTab = AppScreenTab.Search }, icon = Icons.Filled.Home),
                        FloatingNavigationItem("Library", selectedTab == AppScreenTab.Library, { selectedTab = AppScreenTab.Library }, icon = Icons.Filled.Home),
                        FloatingNavigationItem("Settings", selectedTab == AppScreenTab.Settings, { selectedTab = AppScreenTab.Settings }, icon = Icons.Filled.Home),
                    )
                    FloatingNavigationBar(
                        items = navItems,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 416.dp),
                        contentPadding = PaddingValues(top = 10.dp, bottom = 8.dp),
                        compactSize = true,
                        isTopBar = true,
                    )
                }
            }
        }

        compose.waitForIdle()

        // 1. Focus Top Bar Home tab -> stays on Home, TopBarFocus is active
        compose.runOnIdle { assertTrue(TopBarEntry.request(), "TopBarEntry should focus active Home tab") }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Home").assertIsFocused()
        assertEquals(AppScreenTab.Home, selectedTab)
        assertTrue(TopBarFocus.hasFocus)

        // 2. Press Right -> switches DIRECTLY to Search WITHOUT OK and KEEPS focus on Search tab!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        assertEquals(AppScreenTab.Search, selectedTab, "Moving focus to Search tab must switch directly without OK")
        compose.onNodeWithContentDescription("Search").assertIsFocused()
        assertTrue(TopBarFocus.hasFocus, "RootTabHost must NOT wipe TopBar focus when switching tabs from TopBar")

        // 3. Press Right again -> switches DIRECTLY to Library and KEEPS focus on Library tab!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        assertEquals(AppScreenTab.Library, selectedTab)
        compose.onNodeWithContentDescription("Library").assertIsFocused()
        assertTrue(TopBarFocus.hasFocus)

        // 4. Press Down from Library tab -> drops straight into Library's predefined semantic ContentEntry!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("Library_entry").assertIsFocused()
        assertFalse(TopBarFocus.hasFocus)
    }

    @Test
    fun phoneBottomBarDoesNotAutoSwitchOnFocusOrBindDownToContentEntry() {
        var selectedTab by mutableStateOf(AppScreenTab.Home)
        var focusManagerRef: FocusManager? = null
        val tab0Requester = FocusRequester()

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(411.dp, 891.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(24.dp)
                            .size(160.dp, 48.dp)
                            .testTag("phone_content")
                            .nuvioPrimaryContentEntry(priority = 1)
                            .clickable {},
                    ) {
                        Text("Phone Content")
                    }

                    val navItems = listOf(
                        FloatingNavigationItem("Home", selectedTab == AppScreenTab.Home, { selectedTab = AppScreenTab.Home }, icon = Icons.Filled.Home),
                        FloatingNavigationItem("Search", selectedTab == AppScreenTab.Search, { selectedTab = AppScreenTab.Search }, icon = Icons.Filled.Home),
                    )
                    FloatingNavigationBar(
                        items = navItems,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .focusRequester(tab0Requester),
                        isTopBar = false,
                    )
                }
            }
        }

        compose.waitForIdle()
        // Focus content, then Down to bottom bar Home tab, then Right to Search tab
        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithTag("phone_content").assertIsFocused()

        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Home").assertIsFocused()

        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Search").assertIsFocused()
        // Phone bottom bar MUST NOT auto-switch on focus!
        assertEquals(AppScreenTab.Home, selectedTab, "Phone bottom bar (isTopBar=false) must not auto-switch on focus")
        assertFalse(TopBarFocus.hasFocus, "Phone bottom bar must not set TopBarFocus.hasFocus")
    }

    @Test
    fun playerModernControlsImmediateDownFromPlayPauseLandsOnStopWithoutWaiting250ms() {
        var focusManagerRef: FocusManager? = null
        var shouldPlay by mutableStateOf(true)
        var stopClicks = 0

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    PlayerControlsShell(
                        title = "Test Movie",
                        streamTitle = "1080p",
                        providerName = "SMB",
                        seasonNumber = null,
                        episodeNumber = null,
                        episodeTitle = null,
                        // Snapshot intentionally still reports isPlaying=true (simulating 250ms poll lag!)
                        playbackSnapshot = PlayerPlaybackSnapshot(
                            isLoading = false,
                            isPlaying = true,
                            durationMs = 600_000L,
                            positionMs = 120_000L,
                        ),
                        displayedPositionMs = 120_000L,
                        metrics = PlayerLayoutMetrics.fromWidth(960.dp),
                        resizeMode = PlayerResizeMode.Fit,
                        isLocked = false,
                        useLegacyLayout = false,
                        showPlaybackControls = true,
                        shouldPlay = shouldPlay,
                        isModalOpen = false,
                        onLockToggle = {},
                        onBack = { stopClicks++ },
                        onTogglePlayback = { shouldPlay = !shouldPlay },
                        onSeekBack = {},
                        onSeekForward = {},
                        onResizeModeClick = {},
                        onSpeedClick = {},
                        onSubtitleClick = {},
                        onAudioClick = {},
                        onScrubChange = {},
                        onScrubFinished = {},
                        horizontalSafePadding = 0.dp,
                    )
                }
            }
        }

        compose.waitForIdle()
        // Initial TV focus lands on Play/Pause
        compose.onNodeWithContentDescription("Pause").assertIsFocused()

        // Immediately toggle shouldPlay = false (snapshot still says isPlaying = true) and press Down -> MUST land on Stop!
        shouldPlay = false
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Down from Play/Pause must move focus to Stop")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Stop").assertIsFocused()
        assertEquals(0, stopClicks)
    }

    @Test
    fun playerLegacyControlsImmediateDownFromPlayPauseLandsOnStopWithoutWaiting250ms() {
        var focusManagerRef: FocusManager? = null
        var shouldPlay by mutableStateOf(true)

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    PlayerControlsShell(
                        title = "Test Movie",
                        streamTitle = "1080p",
                        providerName = "SMB",
                        seasonNumber = null,
                        episodeNumber = null,
                        episodeTitle = null,
                        playbackSnapshot = PlayerPlaybackSnapshot(
                            isLoading = false,
                            isPlaying = true,
                            durationMs = 600_000L,
                            positionMs = 120_000L,
                        ),
                        displayedPositionMs = 120_000L,
                        metrics = PlayerLayoutMetrics.fromWidth(960.dp),
                        resizeMode = PlayerResizeMode.Fit,
                        isLocked = false,
                        useLegacyLayout = true,
                        showPlaybackControls = true,
                        shouldPlay = shouldPlay,
                        isModalOpen = false,
                        onLockToggle = {},
                        onBack = {},
                        onTogglePlayback = { shouldPlay = !shouldPlay },
                        onSeekBack = {},
                        onSeekForward = {},
                        onResizeModeClick = {},
                        onSpeedClick = {},
                        onSubtitleClick = {},
                        onAudioClick = {},
                        onScrubChange = {},
                        onScrubFinished = {},
                        horizontalSafePadding = 0.dp,
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithContentDescription("Pause").assertIsFocused()

        shouldPlay = false
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Down from Play/Pause in legacy layout must move focus to Stop")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Stop").assertIsFocused()
    }

    @Test
    fun playerOverlayScaffoldAndSidePanelScrimsDoNotTrapFocusAndAutoSeedControls() {
        var overlayVisible by mutableStateOf(false)
        var panelVisible by mutableStateOf(false)

        compose.setContent {
            NuvioTheme {
                Box(modifier = Modifier.size(960.dp, 540.dp)) {
                    PlayerOverlayScaffold(
                        visible = overlayVisible,
                        onDismiss = {},
                    ) {
                        Box(
                            modifier = Modifier
                                .size(200.dp, 48.dp)
                                .testTag("overlay_first_control")
                                .clickable {},
                        ) {
                            Text("English Track")
                        }
                    }
                    PlayerSidePanel(
                        visible = panelVisible,
                        onDismiss = {},
                    ) {
                        Box(
                            modifier = Modifier
                                .size(200.dp, 48.dp)
                                .testTag("panel_first_control")
                                .clickable {},
                        ) {
                            Text("Chapter 1")
                        }
                    }
                }
            }
        }

        compose.waitForIdle()

        // Opening PlayerOverlayScaffold seeds focus directly onto its first control (NOT a dismiss scrim)
        overlayVisible = true
        compose.waitForIdle()
        compose.onNodeWithTag("overlay_first_control").assertIsFocused()

        overlayVisible = false
        compose.waitForIdle()

        // Opening PlayerSidePanel seeds focus directly onto its first control (NOT scrim or panel container)
        panelVisible = true
        compose.waitForIdle()
        compose.onNodeWithTag("panel_first_control").assertIsFocused()
    }

    @Test
    fun searchAutoFocusesFirstFilmFoundOnceImeClosesViaKeyboardActiveFlow() {
        val searchSection = HomeCatalogSection(
            key = "addon:movies",
            title = "Movies",
            subtitle = "Movies",
            addonName = "Cinemeta",
            target = CatalogTarget.Addon("https://example.com/manifest.json", "movie", "top"),
            items = listOf(
                MetaPreview(id = "tt0133093", type = "movie", name = "The Matrix"),
                MetaPreview(id = "tt0234215", type = "movie", name = "The Matrix Reloaded"),
            ),
        )
        var sections by mutableStateOf<List<HomeCatalogSection>>(emptyList())

        compose.setContent {
            NuvioTheme {
                val inputRequester = remember { FocusRequester() }
                val firstResultRequester = remember { FocusRequester() }
                var firstResultFocused by remember { mutableStateOf(false) }
                val isKeyboardActive by PlatformVirtualKeyboard.isKeyboardActiveFlow.collectAsState()
                var wasKeyboardActive by remember { mutableStateOf(isKeyboardActive) }
                var pendingAutoFocus by remember { mutableStateOf(false) }

                LaunchedEffect(isKeyboardActive) {
                    if (wasKeyboardActive && !isKeyboardActive) {
                        pendingAutoFocus = true
                    }
                    wasKeyboardActive = isKeyboardActive
                }

                val firstKey = sections.firstOrNull()?.items?.firstOrNull()?.id
                LaunchedEffect(pendingAutoFocus, firstKey, isKeyboardActive) {
                    if (!pendingAutoFocus || firstKey == null || isKeyboardActive) return@LaunchedEffect
                    firstResultFocused = false
                    repeat(6) {
                        withFrameNanos { }
                        runCatching { firstResultRequester.requestFocus() }
                        if (firstResultFocused) {
                            pendingAutoFocus = false
                            return@LaunchedEffect
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NuvioInputField(
                        value = "Matrix",
                        onValueChange = {},
                        placeholder = "Search",
                        modifier = Modifier
                            .testTag("search_box")
                            .focusRequester(inputRequester),
                    )
                    sections.forEachIndexed { idx, section ->
                        HomeCatalogRowSection(
                            section = section,
                            firstItemFocusRequester = if (idx == 0) firstResultRequester else null,
                            onFirstItemFocusChanged = if (idx == 0) { focused -> firstResultFocused = focused } else null,
                            onPosterClick = {},
                        )
                    }
                }
            }
        }

        // 1. User is typing with TV IME open; debounced results arrive while IME is still active.
        AndroidTvNavigationBridge.setImeEditingGateActive(true)
        assertTrue(PlatformVirtualKeyboard.isKeyboardActiveFlow.value)
        sections = listOf(searchSection)
        compose.waitForIdle()
        // First film is NOT focused yet while keyboard is active.
        val firstFilmCard = hasText("The Matrix") and hasClickAction()
        compose.onNode(firstFilmCard).assertIsNotFocused()

        // 2. Keyboard closes -> isKeyboardActiveFlow emits false -> first film is IMMEDIATELY focused!
        AndroidTvNavigationBridge.setImeEditingGateActive(false)
        assertFalse(PlatformVirtualKeyboard.isKeyboardActiveFlow.value)
        compose.waitForIdle()
        compose.onNode(firstFilmCard).assertIsFocused()
    }

    @Test
    fun posterZoomActionOverlayKeepsComposeFocusOwnershipAndSeedsFirstActionOnAndroidTv() {
        var firstTriggered = 0

        compose.setContent {
            val hazeState = rememberHazeState()
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    NuvioPosterZoomActionOverlay(
                        imageUrl = null,
                        title = "Interstellar",
                        subtitle = "2014",
                        anchor = null,
                        actions = listOf(
                            PosterZoomOverlayAction(
                                icon = Icons.Filled.PlayArrow,
                                label = "Watch Now",
                                onSelected = { firstTriggered++ },
                            ),
                            PosterZoomOverlayAction(
                                icon = Icons.Filled.Info,
                                label = "File Details",
                                onSelected = {},
                            ),
                        ),
                        hazeState = hazeState,
                        onDismissed = {},
                    )
                }
            }
        }

        compose.waitForIdle()
        // Android TV MUST keep deferNavigationToCompose = true (never switch back to desktop engine!)
        assertTrue(
            ControllerFocusEngine.deferNavigationToCompose,
            "PosterZoomActionOverlay must preserve Compose focus ownership on Android TV",
        )
        // First action row must be auto-focused via Compose FocusRequester
        compose.onNodeWithText("Watch Now").assertIsFocused()
        assertEquals(0, firstTriggered)
    }

    @Test
    fun horizontalShelfFocusGroupOnEnterRestoresLastFocusedCardAcrossRows() {
        var focusManagerRef: FocusManager? = null
        val row0 = listOf("A0", "A1", "A2")
        val row1 = listOf("B0", "B1", "B2")

        compose.setContent {
            NuvioTheme {
                Column(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    NuvioShelfSection(
                        title = "Row 0",
                        entries = row0,
                    ) { label ->
                        Box(
                            modifier = Modifier
                                .size(140.dp, 180.dp)
                                .testTag(label)
                                .clickable {},
                        ) {
                            Text(label)
                        }
                    }
                    NuvioShelfSection(
                        title = "Row 1",
                        entries = row1,
                    ) { label ->
                        Box(
                            modifier = Modifier
                                .size(140.dp, 180.dp)
                                .testTag(label)
                                .clickable {},
                        ) {
                            Text(label)
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next)) }
        compose.waitForIdle()
        compose.onNodeWithTag("A0").assertIsFocused()

        // Move Right to A1
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        compose.onNodeWithTag("A1").assertIsFocused()

        // Move Down into Row 1 -> enters Row 1's remembered/first visible item (B0)
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("B0").assertIsFocused()

        // Move Up back into Row 0 -> onEnter restores A1!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up)) }
        compose.waitForIdle()
        compose.onNodeWithTag("A1").assertIsFocused()
    }

    @Test
    fun settingsTwoPaneSidebarKeepsFocusAfter200msAndSubPageSkipsBackButton() {
        // 1. Unit contract for the 200ms race guard in SettingsScreen
        assertFalse(shouldRunSinglePaneSettingsPageSeed(SettingsPage.Root, isTwoPane = false))
        assertFalse(shouldRunSinglePaneSettingsPageSeed(SettingsPage.Root, isTwoPane = true))
        assertFalse(shouldRunSinglePaneSettingsPageSeed(SettingsPage.Playback, isTwoPane = true))
        assertTrue(shouldRunSinglePaneSettingsPageSeed(SettingsPage.Playback, isTwoPane = false))

        // 2. Live TabletSettingsScreen at 960x540dp
        var page by mutableStateOf(SettingsPage.Root)
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    TabletSettingsScreen(
                        page = page,
                        topChromePadding = 16.dp,
                        scrollToTopRequests = emptyFlow(),
                        onPageChange = { page = it },
                        onNavigateBack = { page = SettingsPage.Root },
                        showInternalHeader = true,
                        rememberLastProfileEnabled = true,
                        selectedTheme = AppTheme.GOLD,
                        onThemeSelected = {},
                        amoledEnabled = false,
                        onAmoledToggle = {},
                        liquidGlassNativeTabBarSupported = false,
                        appIconState = AppIconSettingsState(),
                        onAppIconSelected = {},
                        onAppIconFailureDismissed = {},
                        selectedAppLanguage = AppLanguage.DEVICE,
                        onAppLanguageSelected = {},
                        episodeReleaseNotificationsUiState = EpisodeReleaseNotificationsUiState(),
                        tmdbSettings = TmdbSettings(),
                        mdbListSettings = MdbListSettings(),
                        debridSettings = DebridSettings(),
                        traktAuthUiState = TraktAuthUiState(),
                        simklAuthUiState = SimklAuthUiState(),
                        traktCommentsEnabled = false,
                        mdbListConnected = false,
                        trackingSettingsUiState = TrackingSettingsUiState(),
                        homescreenHeroEnabled = true,
                        homescreenShowCatalogType = false,
                        homescreenHideUnreleasedContent = false,
                        homescreenItems = emptyList(),
                        homescreenCatalogLoading = false,
                        homescreenCatalogErrorMessage = null,
                        metaScreenSettingsUiState = MetaScreenSettingsUiState(),
                        continueWatchingPreferencesUiState = ContinueWatchingPreferencesUiState(),
                        posterCardStyleUiState = PosterCardStyleUiState(),
                    )
                }
            }
        }

        compose.waitForIdle()
        // ContentEntry on SettingsPage.Root lands on the active sidebar category ("Look")
        val lookSidebarItem = hasText("Look") and hasClickAction()
        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNode(lookSidebarItem).assertIsFocused()

        // Advance well past the old 200ms timer -> focus MUST stay in sidebar (never yanked!)
        compose.mainClock.advanceTimeBy(350L)
        compose.waitForIdle()
        compose.onNode(lookSidebarItem).assertIsFocused()

        // Pressing Down in sidebar focuses next category and auto-selects it
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNode(lookSidebarItem).assertIsNotFocused()

        // Opening a sub-page seeds focus onto a real setting in the right pane, NOT TabletPageHeader's Back button!
        page = SettingsPage.Playback
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsNotFocused()
        assertTrue(FocusPresence.hasAnyFocus, "Opening a settings sub-page must seed focus onto its first real setting")
    }

    @Test
    fun topBarDownSafelyFallsBackWhenPriorityOneEntryIsUnattachedOrUnfocusable() {
        var focusManagerRef: FocusManager? = null
        val staleKey = Any()
        val unattachedRequester = FocusRequester()
        // Register an unattached priority-1 requester (simulating a recycled LazyRow/LazyColumn item)
        ContentEntry.register(staleKey, unattachedRequester, priority = 1)
        try {
            compose.setContent {
                NuvioTheme {
                    Box(
                        modifier = Modifier
                            .size(960.dp, 540.dp)
                            .nuvioTrackFocusPresence(),
                    ) {
                        focusManagerRef = LocalFocusManager.current
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = 110.dp, start = 32.dp)
                                .nuvioContentEntry(),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(220.dp, 52.dp)
                                    .testTag("fallback_content_item")
                                    .clickable {},
                            ) {
                                Text("Fallback Item")
                            }
                        }

                        val navItems = listOf(
                            FloatingNavigationItem("Home", true, {}, icon = Icons.Filled.Home),
                            FloatingNavigationItem("Library", false, {}, icon = Icons.Filled.Home),
                        )
                        FloatingNavigationBar(
                            items = navItems,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .widthIn(max = 416.dp),
                            contentPadding = PaddingValues(top = 10.dp, bottom = 8.dp),
                            compactSize = true,
                            isTopBar = true,
                        )
                    }
                }
            }

            compose.waitForIdle()
            compose.runOnIdle { assertTrue(TopBarEntry.request()) }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Home").assertIsFocused()

            // Pressing Down from Top Bar MUST NOT throw IllegalStateException and MUST fall back cleanly to priority-0 content!
            compose.runOnIdle {
                assertTrue(
                    focusManagerRef!!.moveFocus(FocusDirection.Down),
                    "Down from Top Bar must safely fall back from an unattached priority-1 entry to priority-0 content",
                )
            }
            compose.waitForIdle()
            compose.onNodeWithTag("fallback_content_item").assertIsFocused()
        } finally {
            ContentEntry.unregister(staleKey)
        }
    }

    @Test
    fun playerPauseThenImmediateNextFrameDownStaysOnStopWithoutBeingYankedBackToPlayPause() {
        var focusManagerRef: FocusManager? = null
        var shouldPlay by mutableStateOf(true)

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    PlayerControlsShell(
                        title = "Immediate Down Race",
                        streamTitle = "1080p",
                        providerName = "SMB",
                        seasonNumber = null,
                        episodeNumber = null,
                        episodeTitle = null,
                        playbackSnapshot = PlayerPlaybackSnapshot(
                            isLoading = false,
                            isPlaying = true,
                            durationMs = 600_000L,
                            positionMs = 120_000L,
                        ),
                        displayedPositionMs = 120_000L,
                        metrics = PlayerLayoutMetrics.fromWidth(960.dp),
                        resizeMode = PlayerResizeMode.Fit,
                        isLocked = false,
                        useLegacyLayout = false,
                        showPlaybackControls = true,
                        shouldPlay = shouldPlay,
                        isModalOpen = false,
                        onLockToggle = {},
                        onBack = {},
                        onTogglePlayback = { shouldPlay = !shouldPlay },
                        onSeekBack = {},
                        onSeekForward = {},
                        onResizeModeClick = {},
                        onSpeedClick = {},
                        onSubtitleClick = {},
                        onAudioClick = {},
                        onScrubChange = {},
                        onScrubFinished = {},
                        horizontalSafePadding = 0.dp,
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithContentDescription("Pause").assertIsFocused()

        // Pause playback and immediately move Down on the very next frame (before any multi-frame LaunchedEffect settles).
        compose.mainClock.autoAdvance = false
        shouldPlay = false
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Immediate Down after Pause must focus Stop")
        }
        // Advance 10 more frames: the pause effect MUST NOT yank focus off Stop back onto Play/Pause!
        repeat(10) {
            compose.mainClock.advanceTimeByFrame()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Stop").assertIsFocused()
    }

    @Test
    fun playerSidePanelAndOverlayScaffoldTrapDirectionalFocusAndRestorePlayPauseOnClose() {
        var focusManagerRef: FocusManager? = null
        var panelVisible by mutableStateOf(false)
        var overlayVisible by mutableStateOf(false)

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    PlayerControlsShell(
                        title = "Modal Trap Test",
                        streamTitle = "1080p",
                        providerName = "SMB",
                        seasonNumber = null,
                        episodeNumber = null,
                        episodeTitle = null,
                        playbackSnapshot = PlayerPlaybackSnapshot(
                            isLoading = false,
                            isPlaying = true,
                            durationMs = 600_000L,
                            positionMs = 120_000L,
                        ),
                        displayedPositionMs = 120_000L,
                        metrics = PlayerLayoutMetrics.fromWidth(960.dp),
                        resizeMode = PlayerResizeMode.Fit,
                        isLocked = false,
                        useLegacyLayout = false,
                        showPlaybackControls = true,
                        shouldPlay = true,
                        isModalOpen = panelVisible || overlayVisible,
                        onLockToggle = {},
                        onBack = {},
                        onTogglePlayback = {},
                        onSeekBack = {},
                        onSeekForward = {},
                        onResizeModeClick = {},
                        onSpeedClick = {},
                        onSubtitleClick = {},
                        onAudioClick = {},
                        onScrubChange = {},
                        onScrubFinished = {},
                        horizontalSafePadding = 0.dp,
                    )
                    PlayerSidePanel(
                        visible = panelVisible,
                        onDismiss = { panelVisible = false },
                    ) {
                        Box(
                            modifier = Modifier
                                .size(200.dp, 48.dp)
                                .testTag("side_panel_item")
                                .clickable {},
                        ) {
                            Text("Episode 1")
                        }
                    }
                    PlayerOverlayScaffold(
                        visible = overlayVisible,
                        onDismiss = { overlayVisible = false },
                    ) {
                        Box(
                            modifier = Modifier
                                .size(200.dp, 48.dp)
                                .testTag("overlay_item")
                                .clickable {},
                        ) {
                            Text("English Audio")
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithContentDescription("Pause").assertIsFocused()

        // Open side panel -> focus enters panel, and pressing Left/Up/Down/Right CANNOT escape behind scrim to Pause!
        panelVisible = true
        compose.waitForIdle()
        compose.onNodeWithTag("side_panel_item").assertIsFocused()
        compose.runOnIdle {
            val fm = checkNotNull(focusManagerRef)
            fm.moveFocus(FocusDirection.Left)
            fm.moveFocus(FocusDirection.Up)
            fm.moveFocus(FocusDirection.Down)
            fm.moveFocus(FocusDirection.Right)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("side_panel_item").assertIsFocused()
        compose.onNodeWithContentDescription("Pause").assertIsNotFocused()

        // Close side panel -> Play/Pause regains focus cleanly!
        panelVisible = false
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Pause").assertIsFocused()

        // Open overlay scaffold -> focus trapped inside overlay even with PlayerControlsShell active behind it!
        overlayVisible = true
        compose.waitForIdle()
        compose.onNodeWithTag("overlay_item").assertIsFocused()
        compose.runOnIdle {
            val fm = checkNotNull(focusManagerRef)
            fm.moveFocus(FocusDirection.Right)
            fm.moveFocus(FocusDirection.Down)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("overlay_item").assertIsFocused()
        compose.onNodeWithContentDescription("Pause").assertIsNotFocused()
    }

    @Test
    fun settingsSubPageReEntryFromTopBarAndRightFromSidebarSkipBackButtonWhileUpReachesBack() {
        var page by mutableStateOf(SettingsPage.Playback)
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    TabletSettingsScreen(
                        page = page,
                        topChromePadding = 72.dp,
                        scrollToTopRequests = emptyFlow(),
                        onPageChange = { page = it },
                        onNavigateBack = { page = SettingsPage.Root },
                        showInternalHeader = true,
                        rememberLastProfileEnabled = true,
                        selectedTheme = AppTheme.GOLD,
                        onThemeSelected = {},
                        amoledEnabled = false,
                        onAmoledToggle = {},
                        liquidGlassNativeTabBarSupported = false,
                        appIconState = AppIconSettingsState(),
                        onAppIconSelected = {},
                        onAppIconFailureDismissed = {},
                        selectedAppLanguage = AppLanguage.DEVICE,
                        onAppLanguageSelected = {},
                        episodeReleaseNotificationsUiState = EpisodeReleaseNotificationsUiState(),
                        tmdbSettings = TmdbSettings(),
                        mdbListSettings = MdbListSettings(),
                        debridSettings = DebridSettings(),
                        traktAuthUiState = TraktAuthUiState(),
                        simklAuthUiState = SimklAuthUiState(),
                        traktCommentsEnabled = false,
                        mdbListConnected = false,
                        trackingSettingsUiState = TrackingSettingsUiState(),
                        homescreenHeroEnabled = true,
                        homescreenShowCatalogType = false,
                        homescreenHideUnreleasedContent = false,
                        homescreenItems = emptyList(),
                        homescreenCatalogLoading = false,
                        homescreenCatalogErrorMessage = null,
                        metaScreenSettingsUiState = MetaScreenSettingsUiState(),
                        continueWatchingPreferencesUiState = ContinueWatchingPreferencesUiState(),
                        posterCardStyleUiState = PosterCardStyleUiState(),
                    )
                    FloatingNavigationBar(
                        items = listOf(
                            FloatingNavigationItem("Home", false, {}, icon = Icons.Filled.Home),
                            FloatingNavigationItem("Settings", true, {}, icon = Icons.Filled.Home),
                        ),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 416.dp),
                        contentPadding = PaddingValues(top = 10.dp, bottom = 8.dp),
                        compactSize = true,
                        isTopBar = true,
                    )
                }
            }
        }

        compose.waitForIdle()
        // 1. Initial sub-page open focuses first real setting, NOT Back button
        compose.onNodeWithContentDescription("Back").assertIsNotFocused()
        assertTrue(FocusPresence.hasAnyFocus)

        // 2. Move focus to Top Bar, then press Down -> MUST skip Back button and land on first real setting!
        compose.runOnIdle { assertTrue(TopBarEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Settings").assertIsFocused()

        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsNotFocused()
        assertFalse(TopBarFocus.hasFocus)
        assertTrue(FocusPresence.hasAnyFocus)

        // 3. Move Left to Sidebar, then Right back into sub-page -> MUST skip Back button!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left)) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsNotFocused()
        assertTrue(FocusPresence.hasAnyFocus)

        // 4. From the first real setting, pressing Up MUST still reach the Back button naturally!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()
    }

    @Test
    fun dropdownMenuSeedsFirstItemFocusOnAndroidTv() {
        var expanded by mutableStateOf(true)
        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(640.dp, 360.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    Menu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                    ) {
                        MenuItem(text = "Play Now", onClick = {})
                        MenuItem(text = "File Details", onClick = {})
                    }
                }
            }
        }

        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        compose.onNodeWithText("Play Now").assertIsFocused()
    }

    @Test
    fun realSearchScreenAutoFocusesFirstFilmFoundAfterSubmitAndImeDismissal() {
        val provider = FakeServerProvider()
        val conn = runBlocking {
            ServerProviders.registered.removeAll { it.id == provider.id }
            ServerProviders.registered += provider
            ServerRepository.connect(provider) {
                ServerSignIn(
                    address = "smb://nas.local/Movies",
                    serverName = "Test NAS",
                    serverId = "search-focus-test",
                    userId = "guest",
                    userName = "Guest",
                    token = "tok",
                )
            }
        }
        SearchRepository.clear()
        try {
            compose.setContent {
                NuvioTheme {
                    PlatformTvImeGate {
                        Box(
                            modifier = Modifier
                                .size(960.dp, 540.dp)
                                .nuvioTrackFocusPresence(),
                        ) {
                            SearchScreen(
                                topChromePadding = 72.dp,
                                onPosterClick = {},
                            )
                        }
                    }
                }
            }

            compose.waitForIdle()
            // Type a search query and press IME Search action on the real SearchScreen composable.
            AndroidTvNavigationBridge.setImeEditingGateActive(true)
            compose.onNode(hasSetTextAction()).performTextInput("Item")
            compose.onNode(hasSetTextAction()).performImeAction()
            AndroidTvNavigationBridge.setImeEditingGateActive(false)

            // Wait for SearchRepository async server search + SearchScreen auto-focus effect.
            var focused = false
            val firstFilmCard = hasText("Item 7") and hasClickAction()
            for (attempt in 0 until 60) {
                compose.mainClock.advanceTimeBy(50L)
                compose.waitForIdle()
                val matches = compose.onAllNodes(firstFilmCard).fetchSemanticsNodes()
                if (matches.isNotEmpty()) {
                    val isFocusedNow = runCatching {
                        compose.onAllNodes(firstFilmCard)[0].assertIsFocused()
                        true
                    }.getOrDefault(false)
                    if (isFocusedNow) {
                        focused = true
                        break
                    }
                }
                Thread.sleep(20L)
            }
            val ui = SearchRepository.uiState.value
            val matchedNodes = compose.onAllNodes(firstFilmCard).fetchSemanticsNodes()
            assertTrue(
                focused,
                "Real SearchScreen must auto-focus first film 'Item 7' after submit/IME close. " +
                    "searchUiState=(loading=${ui.isLoading}, sections=${ui.sections.size}, items=${ui.sections.flatMap { it.items }.map { it.name }}, reason=${ui.emptyStateReason}, err=${ui.errorMessage}), " +
                    "matchedNodes=${matchedNodes.size}, kbActive=${PlatformVirtualKeyboard.isKeyboardActiveFlow.value}, hasAnyFocus=${FocusPresence.hasAnyFocus}",
            )
            compose.onNode(hasSetTextAction()).assertIsNotFocused()
            if (matchedNodes.size > 1) {
                compose.onAllNodes(firstFilmCard)[1].assertIsNotFocused()
            }
        } finally {
            SearchRepository.clear()
            ServerRepository.remove(conn.id)
            ServerProviders.registered.removeAll { it.id == provider.id }
        }
    }
}
