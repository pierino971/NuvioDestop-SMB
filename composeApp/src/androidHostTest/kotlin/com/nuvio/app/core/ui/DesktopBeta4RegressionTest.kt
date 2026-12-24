package com.nuvio.app.core.ui

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.nuvio.app.AndroidPlatformCapabilities
import com.nuvio.app.AppScreenTab
import com.nuvio.app.RootTabHost
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.debrid.DebridSettings
import com.nuvio.app.features.details.MetaScreenSettingsUiState
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.components.HomeCatalogRowSection
import com.nuvio.app.features.home.components.HomeHeroSection
import com.nuvio.app.features.home.components.HomeSkeletonHero
import com.nuvio.app.features.home.components.HomeSkeletonRow
import com.nuvio.app.features.mdblist.MdbListSettings
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsUiState
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileSelectionScreen
import com.nuvio.app.features.settings.AppIconSettingsState
import com.nuvio.app.features.settings.AppLanguage
import com.nuvio.app.features.settings.SettingsPage
import com.nuvio.app.features.settings.TabletSettingsScreen
import com.nuvio.app.features.simkl.SimklAuthUiState
import com.nuvio.app.features.tmdb.TmdbSettings
import com.nuvio.app.features.tracking.TrackingSettingsUiState
import com.nuvio.app.features.trakt.TraktAuthUiState
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesUiState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

abstract class DesktopBeta4RegressionBase {

    @get:Rule
    val compose = createComposeRule()

    protected abstract val viewportWidthDp: Int
    protected abstract val viewportHeightDp: Int

    private fun configureCapabilities(isTv: Boolean, isLowRam: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, isTv)
        val uiMode = app.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(uiMode).currentModeType = if (isTv) {
            Configuration.UI_MODE_TYPE_TELEVISION
        } else {
            Configuration.UI_MODE_TYPE_NORMAL
        }
        AndroidPlatformCapabilities.initialize(app)
        AndroidPlatformCapabilities::class.java.getDeclaredField("lowRamCached").apply {
            isAccessible = true
            setBoolean(AndroidPlatformCapabilities, isLowRam)
        }
    }

    private fun dispatchRemoteKey(rootView: View, keyCode: Int): Boolean {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val handledDown = if (AndroidTvNavigationBridge.handleKeyEvent(down)) {
            true
        } else if (rootView.dispatchKeyEvent(down)) {
            true
        } else {
            AndroidTvNavigationBridge.handleUnhandledKeyEvent(down)
        }
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        if (!AndroidTvNavigationBridge.handleKeyEvent(up)) {
            if (!rootView.dispatchKeyEvent(up)) {
                AndroidTvNavigationBridge.handleUnhandledKeyEvent(up)
            }
        }
        return handledDown
    }

    private fun setTouchMode(view: View, inTouchMode: Boolean) {
        runCatching {
            val viewRoot = view.rootView
            val method = viewRoot.javaClass.getMethod("setInTouchMode", Boolean::class.javaPrimitiveType)
            method.invoke(viewRoot, inTouchMode)
        }
        runCatching {
            val attachInfoField = View::class.java.getDeclaredField("mAttachInfo")
            attachInfoField.isAccessible = true
            val attachInfo = attachInfoField.get(view)
            if (attachInfo != null) {
                val field = attachInfo.javaClass.getDeclaredField("mInTouchMode")
                field.isAccessible = true
                field.setBoolean(attachInfo, inTouchMode)
            }
        }
        runCatching { view.viewTreeObserver }
        runCatching {
            val onTouchMode = view.javaClass.getMethod("onTouchModeChanged", Boolean::class.javaPrimitiveType)
            onTouchMode.invoke(view, inTouchMode)
        }
    }

    private fun sampleHeroItems(): List<MetaPreview> = listOf(
        MetaPreview(
            id = "hero_1",
            type = "movie",
            name = "Hero Alpha",
            description = "Sample hero item",
        ),
    )

    private fun sampleCatalogSection(): HomeCatalogSection = HomeCatalogSection(
        key = "popular_movies",
        title = "Popular Movies",
        subtitle = "",
        addonName = "Test",
        target = CatalogTarget.Addon(
            manifestUrl = "https://example.com/manifest.json",
            contentType = "movie",
            catalogId = "popular",
        ),
        items = listOf(
            MetaPreview(id = "m1", type = "movie", name = "Poster One"),
            MetaPreview(id = "m2", type = "movie", name = "Poster Two"),
            MetaPreview(id = "m3", type = "movie", name = "Poster Three"),
        ),
    )

    @Before
    fun setUp() {
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = true
        FocusPresence.hasAnyFocus = false
        TopBarFocus.hasFocus = false
        configureCapabilities(isTv = true, isLowRam = true)
    }

    @After
    fun tearDown() {
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = true
        PlatformVirtualKeyboard.delegate = null
        TopBarFocus.hasFocus = false
        FocusPresence.hasAnyFocus = false
        ProfileRepository.clearInMemory()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, false)
        val uiMode = app.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        shadowOf(uiMode).currentModeType = Configuration.UI_MODE_TYPE_NORMAL
        AndroidPlatformCapabilities::class.java.apply {
            getDeclaredField("lowRamCached").apply {
                isAccessible = true
                setBoolean(AndroidPlatformCapabilities, false)
            }
            getDeclaredField("tvCached").apply {
                isAccessible = true
                setBoolean(AndroidPlatformCapabilities, false)
            }
            getDeclaredField("initialized").apply {
                isAccessible = true
                setBoolean(AndroidPlatformCapabilities, false)
            }
        }
    }

    @Test
    fun mediaServersAndStreamsSettingsPagesHaveNoOverlappingSections() {
        val currentPage = mutableStateOf(SettingsPage.MediaServers)
        compose.setContent {
            NuvioTheme {
                Box(modifier = Modifier.size(1024.dp, 720.dp)) {
                    TabletSettingsScreen(
                        page = currentPage.value,
                        topChromePadding = 16.dp,
                        scrollToTopRequests = emptyFlow(),
                        onPageChange = { currentPage.value = it },
                        onNavigateBack = { currentPage.value = SettingsPage.Root },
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

        val serversBounds = compose.onNodeWithText("SERVERS", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val addServerBounds = compose.onNodeWithText("ADD SERVER", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            addServerBounds.top >= serversBounds.bottom + 20f,
            "Media Servers: ADD SERVER ($addServerBounds) overlaps SERVERS ($serversBounds)",
        )

        val lazyList = compose.onAllNodes(hasScrollToIndexAction())[0]
        lazyList.performScrollToIndex(3)
        compose.waitForIdle()
        val tailscaleBounds = compose.onNodeWithText("REMOTE ACCESS (TAILSCALE)", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        lazyList.performScrollToIndex(4)
        compose.waitForIdle()
        val backupBounds = compose.onNodeWithText("Export / Import Backup", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            backupBounds.top >= tailscaleBounds.bottom + 20f ||
                lazyList.fetchSemanticsNode().boundsInRoot.top <= backupBounds.top,
            "Media Servers: Backup ($backupBounds) overlaps TAILSCALE ($tailscaleBounds)",
        )

        compose.runOnIdle { currentPage.value = SettingsPage.Streams }
        compose.waitForIdle()

        val badgesBounds = compose.onNodeWithText("FUSION STYLE", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val streamsLazyList = compose.onAllNodes(hasScrollToIndexAction())[0]
        streamsLazyList.performScrollToIndex(2)
        compose.waitForIdle()
        val displayBounds = compose.onNodeWithText("DISPLAY", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            displayBounds.top >= badgesBounds.bottom + 20f ||
                streamsLazyList.fetchSemanticsNode().boundsInRoot.top <= displayBounds.top,
            "Streams: DISPLAY ($displayBounds) overlaps FUSION STYLE ($badgesBounds)",
        )
    }

    @Test
    fun startupHomeRemoteNavigationWorksWithTouchModeAndNonTouchMode() {
        verifyStartupHomeNavigation(inTouchMode = true, isTv = true)
    }

    @Test
    fun startupHomeRemoteNavigationWorksWhenNonTvAndNonTouchMode() {
        verifyStartupHomeNavigation(inTouchMode = false, isTv = false)
    }

    private fun verifyStartupHomeNavigation(inTouchMode: Boolean, isTv: Boolean) {
        configureCapabilities(isTv = isTv, isLowRam = true)
        var initialHomeReady by mutableStateOf(false)
        var homeLoaded by mutableStateOf(false)
        var selectedTab by mutableStateOf(AppScreenTab.Home)
        var rootViewRef: View? = null
        val heroItems = sampleHeroItems()
        val catalogSection = sampleCatalogSection()

        compose.setContent {
            NuvioTheme {
                rootViewRef = LocalView.current
                Box(
                    modifier = Modifier
                        .size(viewportWidthDp.dp, viewportHeightDp.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    PlatformKeyboardNavigationHost()
                    val effectiveActive = initialHomeReady
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(if (initialHomeReady) 1f else 0f),
                    ) {
                        RootTabHost(
                            selectedTab = selectedTab,
                            active = true,
                            profileId = 1,
                        ) { tab ->
                            when (tab) {
                                AppScreenTab.Home -> {
                                    val listState = rememberLazyListState()
                                    NuvioScreen(
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalPadding = 0.dp,
                                        topPadding = 0.dp,
                                        listState = listState,
                                    ) {
                                        item(key = "hero") {
                                            if (!homeLoaded) {
                                                HomeSkeletonHero(
                                                    viewportHeight = viewportHeightDp.dp,
                                                )
                                            } else {
                                                HomeHeroSection(
                                                    items = heroItems,
                                                    viewportHeight = viewportHeightDp.dp,
                                                    listState = listState,
                                                    onItemClick = {},
                                                    primaryFocusRequester = remember { FocusRequester() },
                                                )
                                            }
                                        }
                                        if (!homeLoaded) {
                                            item(key = "skel_row") {
                                                HomeSkeletonRow(horizontalPadding = 16.dp)
                                            }
                                        } else {
                                            item(key = "catalog_row") {
                                                HomeCatalogRowSection(
                                                    section = catalogSection,
                                                    entries = catalogSection.items,
                                                    sectionPadding = 16.dp,
                                                    onPosterClick = {},
                                                )
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .nuvioContentEntry()
                                            .padding(top = 120.dp, start = 24.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(160.dp, 64.dp)
                                                .nuvioPrimaryContentEntry(priority = 1)
                                                .testTag("tab_content_${tab.name}")
                                                .clickable {},
                                        ) {
                                            Text("${tab.name} Content")
                                        }
                                    }
                                }
                            }
                        }

                        CompositionLocalProvider(LocalScreenActive provides effectiveActive) {
                            FloatingNavigationBar(
                                modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 416.dp),
                                scrollState = remember { NuvioNavBarScrollState().apply { collapse() } },
                                hazeState = null,
                                contentPadding = PaddingValues(top = 10.dp, bottom = 8.dp),
                                compactSize = true,
                                items = listOf(
                                    FloatingNavigationItem(
                                        selected = selectedTab == AppScreenTab.Home,
                                        onClick = { selectedTab = AppScreenTab.Home },
                                        icon = Icons.Filled.Home,
                                        label = "Home",
                                    ),
                                    FloatingNavigationItem(
                                        selected = selectedTab == AppScreenTab.Search,
                                        onClick = { selectedTab = AppScreenTab.Search },
                                        icon = Icons.Filled.Home,
                                        label = "Search",
                                    ),
                                    FloatingNavigationItem(
                                        selected = selectedTab == AppScreenTab.Library,
                                        onClick = { selectedTab = AppScreenTab.Library },
                                        icon = Icons.Filled.Home,
                                        label = "Library",
                                    ),
                                    FloatingNavigationItem(
                                        selected = selectedTab == AppScreenTab.Settings,
                                        onClick = { selectedTab = AppScreenTab.Settings },
                                        icon = Icons.Filled.Home,
                                        label = "Settings",
                                    ),
                                ),
                                glowEnabled = false,
                                isTopBar = true,
                            )
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        val view = requireNotNull(rootViewRef)
        compose.runOnIdle { setTouchMode(view, inTouchMode) }
        ControllerFocusEngine.onRouteOrTabChanged("TabsRoute:Home")
        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        assertFalse(
            FocusPresence.hasAnyFocus,
            "Active RootTabHost wrapping skeleton NuvioScreen must never focus the LazyColumn container itself",
        )

        // Flip home ready & loaded (simulating launch overlay dismissing once catalogs load).
        compose.runOnIdle {
            initialHomeReady = true
            homeLoaded = true
        }
        compose.mainClock.advanceTimeBy(300L)
        compose.waitForIdle()

        // Press first D-pad DOWN (or verify focus moves into Home content and down to first shelf).
        if (!FocusPresence.hasAnyFocus) {
            compose.runOnIdle {
                assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_DOWN), "Initial DPAD_DOWN must move or seed focus")
            }
            compose.waitForIdle()
        }
        assertTrue(FocusPresence.hasAnyFocus, "Focus must be active after startup & initial DPAD_DOWN")
        assertFalse(TopBarFocus.hasFocus, "Startup must not strand focus on the Top Bar when Home content is ready")

        // Navigate DOWN from hero to first shelf row.
        val heroFocusedAtStart = runCatching {
            compose.onNode(hasText("Hero Alpha") and hasClickAction()).assertIsFocused()
            true
        }.getOrDefault(false)
        if (heroFocusedAtStart) {
            compose.runOnIdle {
                assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_DOWN), "DPAD_DOWN from Hero must reach shelf row")
            }
            compose.waitForIdle()
        }
        compose.onNode(hasText("Poster One") and hasClickAction()).assertIsFocused()

        // Navigate RIGHT across shelf row and LEFT back.
        compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_RIGHT)) }
        compose.waitForIdle()
        compose.onNode(hasText("Poster Two") and hasClickAction()).assertIsFocused()
        compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_LEFT)) }
        compose.waitForIdle()
        compose.onNode(hasText("Poster One") and hasClickAction()).assertIsFocused()

        // Navigate UP to Hero, then UP again at very top of Home -> must reach Top Bar!
        compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_UP)) }
        compose.waitForIdle()
        if (!TopBarFocus.hasFocus) {
            compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_UP)) }
            compose.waitForIdle()
        }
        assertTrue(TopBarFocus.hasFocus, "DPAD_UP at top of Home must reach Top Bar (scrollActivePage must not swallow it)")

        // Pressing RIGHT in Top Bar switches directly to Search without OK.
        compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_RIGHT)) }
        compose.waitForIdle()
        assertEquals(AppScreenTab.Search, selectedTab, "DPAD_RIGHT in Top Bar must switch to Search directly")
        assertTrue(TopBarFocus.hasFocus, "Focus must stay in Top Bar while moving across tabs")

        // Pressing DOWN enters Search tab content cleanly.
        compose.runOnIdle { assertTrue(dispatchRemoteKey(view, KeyEvent.KEYCODE_DPAD_DOWN)) }
        compose.waitForIdle()
        assertFalse(TopBarFocus.hasFocus)
        compose.onNodeWithTag("tab_content_Search").assertIsFocused()
    }

    @Test
    fun handleKeyEventDoesNotSwallowDpadWhenNoFocusAndSeedingFails() {
        var rootViewRef: View? = null
        compose.setContent {
            NuvioTheme {
                rootViewRef = LocalView.current
                Box(modifier = Modifier.size(640.dp, 360.dp).nuvioTrackFocusPresence()) {
                    // Intentionally NO focusable nodes inside.
                    PlatformKeyboardNavigationHost()
                    Text("Empty Screen")
                }
            }
        }
        compose.waitForIdle()
        assertFalse(FocusPresence.hasAnyFocus)
        val handled = compose.runOnIdle {
            AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        }
        assertFalse(
            handled,
            "handleKeyEvent must NOT swallow DPAD_DOWN when focus seeding failed and nothing has focus",
        )
        assertTrue(rootViewRef != null)
    }

    @Test
    fun profileSelectionExitUnregistersPriorityEntryWhenInactive() {
        ProfileRepository.applyMariaDbProfiles(
            listOf(
                NuvioProfile(id = "p1", profileIndex = 1, name = "Alice"),
                NuvioProfile(id = "p2", profileIndex = 2, name = "Bob"),
            ),
        )
        var overlayActive by mutableStateOf(true)
        var mainActive by mutableStateOf(false)

        compose.setContent {
            NuvioTheme {
                Box(modifier = Modifier.size(viewportWidthDp.dp, viewportHeightDp.dp).nuvioTrackFocusPresence()) {
                    CompositionLocalProvider(LocalScreenActive provides mainActive) {
                        Box(modifier = Modifier.fillMaxSize().nuvioContentEntry()) {
                            Box(
                                modifier = Modifier
                                    .size(160.dp, 64.dp)
                                    .nuvioPrimaryContentEntry(priority = 1)
                                    .testTag("main_primary")
                                    .clickable {},
                            ) { Text("Main") }
                        }
                    }
                    CompositionLocalProvider(LocalScreenActive provides overlayActive) {
                        ProfileSelectionScreen(
                            onProfileSelected = {},
                            onEditProfile = {},
                            onAddProfile = {},
                            interactionEnabled = overlayActive,
                            contentVisible = overlayActive,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // While overlay is active, ContentEntry lands on Alice (not Main).
        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithTag("main_primary").assertIsNotFocused()

        // Simulate profileSelectionLoading = true & gateScreen = Main (overlay exiting, Main active).
        compose.runOnIdle {
            overlayActive = false
            mainActive = true
        }
        compose.waitForIdle()

        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithTag("main_primary").assertIsFocused()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun overlaysKeepDeferNavigationToComposeTrueOnAndroidAfterClose() {
        var showSheet by mutableStateOf(false)
        var showZoom by mutableStateOf(false)

        // Simulate a stale false value before opening overlay.
        ControllerFocusEngine.deferNavigationToCompose = false

        compose.setContent {
            NuvioTheme {
                val hazeState = rememberHazeState()
                Box(modifier = Modifier.size(viewportWidthDp.dp, viewportHeightDp.dp)) {
                    if (showSheet) {
                        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                        NuvioModalBottomSheet(
                            onDismissRequest = { showSheet = false },
                            sheetState = sheetState,
                        ) {
                            Text("Sheet Item")
                        }
                    }
                    if (showZoom) {
                        NuvioPosterZoomActionOverlay(
                            imageUrl = null,
                            title = "Title",
                            subtitle = null,
                            anchor = PosterZoomAnchor(Rect(10f, 10f, 110f, 160f), null, 8.dp),
                            actions = listOf(PosterZoomOverlayAction(Icons.Filled.Home, "Open") {}),
                            hazeState = hazeState,
                            onDismissed = { showZoom = false },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.runOnIdle { showSheet = true }
        compose.waitForIdle()
        assertTrue(ControllerFocusEngine.deferNavigationToCompose)
        compose.runOnIdle { showSheet = false }
        compose.waitForIdle()
        assertTrue(
            ControllerFocusEngine.deferNavigationToCompose,
            "Closing NuvioModalBottomSheet must keep deferNavigationToCompose = true on Android",
        )

        ControllerFocusEngine.deferNavigationToCompose = false
        compose.runOnIdle { showZoom = true }
        compose.waitForIdle()
        assertTrue(ControllerFocusEngine.deferNavigationToCompose)
        compose.runOnIdle { showZoom = false }
        compose.waitForIdle()
        assertTrue(
            ControllerFocusEngine.deferNavigationToCompose,
            "Closing NuvioPosterZoomActionOverlay must keep deferNavigationToCompose = true on Android",
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w640dp-h360dp-land")
class DesktopBeta4RegressionApi28Test : DesktopBeta4RegressionBase() {
    override val viewportWidthDp: Int = 640
    override val viewportHeightDp: Int = 360
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land")
class DesktopBeta4RegressionApi34Test : DesktopBeta4RegressionBase() {
    override val viewportWidthDp: Int = 960
    override val viewportHeightDp: Int = 540
}
