package com.nuvio.app.features.details

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.ui.ContentEntry
import com.nuvio.app.core.ui.FocusPresence
import com.nuvio.app.core.ui.MediaFileDetailsDialog
import com.nuvio.app.core.ui.NuvioBackButton
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.Slider
import com.nuvio.app.core.ui.TopBarEntry
import com.nuvio.app.core.ui.nuvioContentEntry
import com.nuvio.app.core.ui.nuvioTrackFocusPresence
import com.nuvio.app.features.details.components.DetailActionButtons
import com.nuvio.app.features.details.components.DetailFloatingHeader
import com.nuvio.app.features.details.components.DetailHero
import com.nuvio.app.features.details.components.DetailSecondaryAction
import com.nuvio.app.features.servers.FakeServerProvider
import com.nuvio.app.features.servers.MediaFileDetailsRequest
import com.nuvio.app.features.servers.ServerFileDetailEntry
import com.nuvio.app.features.servers.ServerItemFileDetails
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.ServerSession
import kotlinx.coroutines.runBlocking
import com.nuvio.app.features.details.components.TabletDetailHero
import com.nuvio.app.features.details.components.isCompactTabletHeroViewport
import com.nuvio.app.features.details.components.tabletDetailHeroMinHeight
import com.nuvio.app.features.search.shouldReusePendingOrLoadedSearch
import com.nuvio.app.features.settings.SettingsSwitchRow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetaDetailsTvFocusTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = true
        ControllerManager.notifyNavigationInput()
        FocusPresence.hasAnyFocus = false
    }

    @After
    fun tearDown() {
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = false
    }

    @Test
    fun tvRemoteCanMoveBetweenBackButtonPlayAndSecondaryActionsAndActivatePlay() {
        var playClicked = 0
        var saveClicked = 0
        var backClicked = 0
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    val listState = rememberLazyListState()
                    val detailContentRequester = remember { FocusRequester() }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(detailContentRequester, forScrollableContainer = true)
                            .zIndex(1f),
                    ) {
                        item(key = "hero") {
                            Spacer(modifier = Modifier.height(300.dp))
                        }
                        item(key = "actions") {
                            DetailActionButtons(
                                playLabel = "Play",
                                playEnabled = true,
                                secondaryActions = listOf(
                                    DetailSecondaryAction(
                                        label = "Add to Library",
                                        icon = Icons.Default.Add,
                                        onClick = { saveClicked++ },
                                    ),
                                ),
                                actionsMenuLabel = "More actions",
                                isTablet = true,
                                onPlayClick = { playClicked++ },
                            )
                        }
                    }

                    NuvioBackButton(
                        onClick = { backClicked++ },
                        contentDescription = "Back",
                        modifier = Modifier
                            .padding(start = 12.dp, top = 8.dp)
                            .focusProperties {
                                down = detailContentRequester
                                right = detailContentRequester
                            }
                            .zIndex(2f),
                    )
                }
            }
        }

        compose.waitForIdle()

        // 1. Seed content entry (mirrors route entry / first D-pad press on Details screen)
        compose.runOnIdle {
            assertTrue(ContentEntry.request(), "ContentEntry.request() should focus Play inside LazyColumn")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // 2. Press UP -> moves focus to Back button
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up), "Up from Play should move to Back")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()

        // 3. Press DOWN from Back button -> MUST reach Play button (previously trapped on Back!)
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Down from Back MUST move to Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // 3b. Press UP to Back again, then RIGHT from Back -> MUST also reach Play button
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up), "Up from Play should return to Back")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right), "Right from Back MUST move to Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // 4. Press RIGHT from Play -> reaches More actions; Enter opens labeled actions dialog
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right), "Right from Play should move to More actions")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("More actions").assertIsFocused()

        compose.onNodeWithContentDescription("More actions").performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()

        // Labeled menu dialog opens and auto-focuses the first labeled action ("Add to Library"); Enter activates & closes it
        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        compose.onNodeWithText("Add to Library").assertIsFocused()
        compose.onNodeWithText("Add to Library").performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(1, saveClicked, "Pressing Enter on Add to Library should invoke onClick")

        // Closing the labeled menu dialog restores TV focus directly to More actions, so Left returns to Play
        compose.mainClock.advanceTimeBy(50L)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("More actions").assertIsFocused()

        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left), "Left from More actions should return to Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        compose.onNodeWithText("Play", useUnmergedTree = false).performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(1, playClicked, "Pressing Enter on Play should invoke onPlayClick")
        assertEquals(0, backClicked)
    }

    @Test
    fun asyncLoadedDetailsMovesFocusFromLoadingBackButtonToPlayAndHandlesDisabledPlay() {
        var loaded by mutableStateOf(false)
        var playEnabled by mutableStateOf(true)
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    if (!loaded) {
                        NuvioBackButton(
                            onClick = {},
                            contentDescription = "Back",
                            modifier = Modifier.padding(start = 12.dp, top = 8.dp),
                        )
                    } else {
                        val primaryFocusRequester = remember { FocusRequester() }
                        LaunchedEffect(Unit) {
                            repeat(6) {
                                withFrameNanos { }
                                val ok = runCatching { primaryFocusRequester.requestFocus() }.isSuccess &&
                                    FocusPresence.hasAnyFocus
                                if (ok) return@LaunchedEffect
                            }
                        }
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .nuvioContentEntry(forScrollableContainer = true)
                                .zIndex(1f),
                        ) {
                            item(key = "hero") { Spacer(modifier = Modifier.height(260.dp)) }
                            item(key = "actions") {
                                DetailActionButtons(
                                    playLabel = "Play",
                                    playEnabled = playEnabled,
                                    secondaryActions = listOf(
                                        DetailSecondaryAction(
                                            label = "Add to Library",
                                            icon = Icons.Default.Add,
                                            onClick = {},
                                        ),
                                    ),
                                    actionsMenuLabel = "More actions",
                                    isTablet = true,
                                    primaryFocusRequester = primaryFocusRequester,
                                    onPlayClick = {},
                                )
                            }
                        }
                        NuvioBackButton(
                            onClick = {},
                            contentDescription = "Back",
                            modifier = Modifier
                                .padding(start = 12.dp, top = 8.dp)
                                .zIndex(2f),
                        )
                    }
                }
            }
        }

        // Loading state: only Back button is focusable
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next))
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()

        // Metadata finishes loading -> focus moves automatically to Play button
        loaded = true
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // If Play is disabled, ContentEntry.request() still focuses More actions cleanly
        playEnabled = false
        compose.waitForIdle()
        compose.runOnIdle {
            focusManagerRef!!.clearFocus(force = true)
            assertTrue(ContentEntry.request())
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("More actions").assertIsFocused()
    }

    @Test
    fun heroTrailerOverlayAndTabletHeroDescriptionDoNotTrapOrHijackFocusFromBackToPlay() {
        var focusManagerRef: FocusManager? = null
        val sampleMeta = MetaDetails(
            id = "tt1234567",
            type = "movie",
            name = "Interstellar",
            description = "A team of explorers travel through a wormhole in space in an attempt to ensure humanity's survival. ".repeat(8),
            genres = listOf("Sci-Fi", "Drama", "Adventure"),
            releaseInfo = "2014",
            runtime = "169 min",
        )

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(1280.dp, 720.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    val detailContentRequester = remember { FocusRequester() }
                    val detailPrimaryFocusRequester = remember { FocusRequester() }
                    var primaryActionsAttached by remember { mutableStateOf(false) }
                    val heroBackDownTarget = if (primaryActionsAttached) {
                        detailPrimaryFocusRequester
                    } else {
                        detailContentRequester
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(detailContentRequester, forScrollableContainer = true)
                            .zIndex(1f),
                    ) {
                        item(key = "hero") {
                            TabletDetailHero(
                                meta = sampleMeta,
                                showOverview = true,
                                showOverallRatings = false,
                                isMdbListActive = false,
                                horizontalPadding = 32.dp,
                                viewportHeight = 720.dp,
                                heroTrailerSourceUrl = null,
                                heroTrailerReady = false,
                                heroTrailerMuted = true,
                                onHeroTrailerMuteToggle = {},
                                onHeightChanged = {},
                                actions = {
                                    DetailActionButtons(
                                        playLabel = "Play",
                                        playEnabled = true,
                                        secondaryActions = listOf(
                                            DetailSecondaryAction(
                                                label = "Add to Library",
                                                icon = Icons.Default.Add,
                                                onClick = {},
                                            ),
                                        ),
                                        actionsMenuLabel = "More actions",
                                        isTablet = true,
                                        primaryFocusRequester = detailPrimaryFocusRequester,
                                        onPrimaryFocusAttached = { primaryActionsAttached = it },
                                        onPlayClick = {},
                                    )
                                },
                            )
                        }
                    }

                    NuvioBackButton(
                        onClick = {},
                        contentDescription = "Back",
                        modifier = Modifier
                            .padding(start = 12.dp, top = 8.dp)
                            .focusProperties {
                                down = heroBackDownTarget
                                right = heroBackDownTarget
                            }
                            .zIndex(2f),
                    )
                }
            }
        }

        compose.waitForIdle()
        // Move to Back button first
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next))
        }
        compose.waitForIdle()
        // Ensure we are on Back button (focus directly via Up if needed)
        compose.runOnIdle {
            repeat(3) { focusManagerRef!!.moveFocus(FocusDirection.Up) }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()

        // Down from Back MUST go directly to Play (skipping ExpandableDescription)
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Down from Back on TabletDetailHero MUST land on Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // Back -> Right MUST also go directly to Play
        compose.runOnIdle {
            repeat(3) { focusManagerRef!!.moveFocus(FocusDirection.Up) }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right), "Right from Back on TabletDetailHero MUST land on Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()
    }

    @Test
    fun detailHeroAndFloatingHeaderAllowDownFromBackToPlay() {
        var focusManagerRef: FocusManager? = null
        val sampleMeta = MetaDetails(
            id = "tt7654321",
            type = "movie",
            name = "Blade Runner",
            genres = listOf("Sci-Fi"),
        )

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    val contentRequester = remember { FocusRequester() }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(contentRequester, forScrollableContainer = true)
                            .zIndex(1f),
                    ) {
                        item(key = "hero") {
                            DetailHero(
                                meta = sampleMeta,
                                isTablet = true,
                                viewportHeight = 540.dp,
                                heroTrailerSourceUrl = null,
                                heroTrailerReady = true,
                            )
                        }
                        item(key = "actions") {
                            DetailActionButtons(
                                playLabel = "Play",
                                playEnabled = true,
                                actionsMenuLabel = "More actions",
                                isTablet = true,
                                onPlayClick = {},
                            )
                        }
                    }
                    DetailFloatingHeader(
                        meta = sampleMeta,
                        isSaved = false,
                        progressProvider = { 1f },
                        interactive = true,
                        onBack = {},
                        onToggleSaved = {},
                        contentFocusRequester = contentRequester,
                        modifier = Modifier.zIndex(2f),
                    )
                }
            }
        }

        compose.waitForIdle()

        // Seed into content -> Play is focused
        compose.runOnIdle {
            assertTrue(ContentEntry.request(), "ContentEntry.request() should focus Play below DetailHero")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // Move Up to DetailFloatingHeader's Back button, then Down MUST return to Play
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up), "Up from Play should reach DetailFloatingHeader")
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down), "Down from DetailFloatingHeader Back must enter Play")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()
    }

    @Test
    fun settingsContentEntryAndSliderConsumeDirectionalKeys() {
        var focusManagerRef: FocusManager? = null
        var sliderValue by mutableFloatStateOf(0.5f)

        compose.setContent {
            NuvioTheme {
                Row(
                    modifier = Modifier
                        .size(960.dp, 300.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    Box(
                        modifier = Modifier
                            .width(200.dp)
                            .height(48.dp)
                            .testTag("settings_rail_item")
                            .focusProperties { right = ContentEntry.requester }
                            .clickable {},
                    ) {
                        Text("Appearance")
                    }
                    Box(modifier = Modifier.fillMaxSize().nuvioContentEntry()) {
                        Slider(
                            value = sliderValue,
                            onValueChange = { sliderValue = it },
                            valueRange = 0f..1f,
                            steps = 9,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_slider"),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()

        // Focus left Settings rail item, then press Right -> MUST enter the Slider via ContentEntry.requester
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("settings_rail_item").assertIsFocused()

        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right), "Right from Settings rail should enter Slider via ContentEntry.requester")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("settings_slider").assertIsFocused()

        // Verify Slider consumes DirectionRight via Compose KeyEvent (before AndroidTvNavigationBridge.handleUnhandledKeyEvent)
        val before = sliderValue
        compose.onNodeWithTag("settings_slider").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        compose.waitForIdle()
        assertTrue(sliderValue > before, "Pressing DirectionRight on focused Slider should increment value (before=$before after=$sliderValue)")
        compose.onNodeWithTag("settings_slider").assertIsFocused()
    }

    @Test
    fun nestedScrollableLazyColumnAndLazyRowMoveRightAndDownDirectlyWithoutContainerTrap() {
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(forScrollableContainer = true),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        items(2) { rowIdx ->
                            LazyRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusProperties { canFocus = false },
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(3) { colIdx ->
                                    Box(
                                        modifier = Modifier
                                            .size(140.dp, 180.dp)
                                            .testTag("card_${rowIdx}_${colIdx}")
                                            .clickable {},
                                    ) {
                                        Text("R${rowIdx}C${colIdx}")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()

        compose.runOnIdle {
            assertTrue(ContentEntry.request(), "ContentEntry.request() should land directly on card_0_0")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("card_0_0").assertIsFocused()

        // Pressing Right moves directly to card_0_1 (no intermediate DOM container stop!)
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        compose.onNodeWithTag("card_0_1").assertIsFocused()

        // Pressing Down moves directly to row 1's card_1_1 (skips LazyRow FocusTargetNode!)
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("card_1_1").assertIsFocused()

        // Pressing Left moves directly to card_1_0
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left)) }
        compose.waitForIdle()
        compose.onNodeWithTag("card_1_0").assertIsFocused()
    }

    @Test
    fun tabletSettingsSidebarAutoSelectsCategoryAndMovesDirectlyToLazyColumnItemsAndBack() {
        var focusManagerRef: FocusManager? = null
        var selectedCategory by mutableStateOf("Look")

        compose.setContent {
            NuvioTheme {
                val categoryEntryRequester = remember { FocusRequester() }
                val rightPaneRequester = remember { FocusRequester() }
                Row(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    Column(
                        modifier = Modifier
                            .width(240.dp)
                            .fillMaxSize()
                            .focusProperties {
                                onEnter = {
                                    if (requestedFocusDirection == FocusDirection.Left) {
                                        categoryEntryRequester.requestFocus()
                                    }
                                }
                            }
                            .focusGroup(),
                    ) {
                        listOf("Look", "Playback", "Addons").forEach { cat ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("sidebar_$cat")
                                    .onFocusChanged {
                                        if (it.isFocused && selectedCategory != cat) {
                                            selectedCategory = cat
                                        }
                                    }
                                    .focusProperties {
                                        right = rightPaneRequester
                                    }
                                    .then(
                                        if (cat == selectedCategory) {
                                            Modifier.focusRequester(categoryEntryRequester)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .clickable { selectedCategory = cat },
                            ) {
                                Text(cat)
                            }
                        }
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(entryRequester = rightPaneRequester, forScrollableContainer = true),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(4) { idx ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .testTag("setting_${selectedCategory}_$idx")
                                    .clickable {},
                            ) {
                                Text("$selectedCategory #$idx")
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()

        // Seed focus on first sidebar item ("Look")
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next)) }
        compose.waitForIdle()
        compose.onNodeWithTag("sidebar_Look").assertIsFocused()

        // Move Down -> auto-selects "Playback" without needing OK click
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("sidebar_Playback").assertIsFocused()
        assertEquals("Playback", selectedCategory)

        // Press Right -> lands directly on first Playback setting (NOT trapped on LazyColumn!)
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right)) }
        compose.waitForIdle()
        compose.onNodeWithTag("setting_Playback_0").assertIsFocused()

        // Move down two settings inside Playback, then press Left -> returns cleanly to active sidebar item ("Playback")!
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("setting_Playback_2").assertIsFocused()

        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left)) }
        compose.waitForIdle()
        compose.onNodeWithTag("sidebar_Playback").assertIsFocused()
        assertEquals("Playback", selectedCategory)
    }

    @Test
    fun searchRecentSectionRemainsMountedWhenMovingDownFromSearchInput() {
        var focusManagerRef: FocusManager? = null
        var query by mutableStateOf("")

        compose.setContent {
            NuvioTheme {
                var isSearchFocused by remember { mutableStateOf(false) }
                var isRecentFocused by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(forScrollableContainer = true),
                    ) {
                        item(key = "input") {
                            NuvioInputField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = "Search",
                                modifier = Modifier
                                    .testTag("search_input")
                                    .onFocusChanged { isSearchFocused = it.isFocused },
                            )
                        }
                        if (query.isBlank() && (isSearchFocused || isRecentFocused)) {
                            item(key = "recent") {
                                Column(
                                    modifier = Modifier.onFocusChanged { isRecentFocused = it.hasFocus },
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("recent_0")
                                            .clickable { query = "Interstellar" },
                                    ) {
                                        Text("Interstellar")
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("recent_1")
                                            .clickable { query = "Dune" },
                                    ) {
                                        Text("Dune")
                                    }
                                }
                            }
                        }
                        item(key = "discover") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(120.dp)
                                    .testTag("discover_card")
                                    .clickable {},
                            ) {
                                Text("Discover")
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithTag("search_input").assertIsFocused()

        // Pressing Down into Recent Searches MUST keep recent rows mounted and focus recent_0.
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("recent_0").assertIsFocused()

        // Pressing Down again reaches recent_1.
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("recent_1").assertIsFocused()

        // Pressing Down past recent searches reaches Discover card cleanly.
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithTag("discover_card").assertIsFocused()
    }

    @Test
    fun settingsSidebarFirstItemPressingUpReachesTopBarEntry() {
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                val topBarRequester = remember { FocusRequester() }
                DisposableEffect(topBarRequester) {
                    TopBarEntry.register(topBarRequester)
                    onDispose { TopBarEntry.unregister(topBarRequester) }
                }
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    // Top bar centered far to the right of the left sidebar (just like Android TV).
                    Box(
                        modifier = Modifier
                            .padding(start = 420.dp, top = 12.dp)
                            .size(120.dp, 40.dp)
                            .focusRequester(topBarRequester)
                            .testTag("top_nav_settings")
                            .clickable {},
                    ) {
                        Text("Settings Tab")
                    }
                    Column(
                        modifier = Modifier
                            .padding(top = 96.dp)
                            .width(240.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("sidebar_first")
                                .focusProperties { up = TopBarEntry.requesterOrDefault }
                                .clickable {},
                        ) {
                            Text("Look")
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next)) }
        compose.waitForIdle()
        // Move focus onto sidebar_first explicitly
        compose.runOnIdle {
            focusManagerRef!!.moveFocus(FocusDirection.Down)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("sidebar_first").assertIsFocused()

        // Pressing Up from sidebar_first jumps straight to the centered Top Nav pill.
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Up)) }
        compose.waitForIdle()
        compose.onNodeWithTag("top_nav_settings").assertIsFocused()
    }

    @Test
    fun mediaFileDetailsDialogRendersDuplicatePathsAndFocusesCloseOnTv() {
        val dupPath = "Series/Dark/1° Serie/S01E01.mkv"
        val fileDetailsCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val customProvider = object : com.nuvio.app.features.servers.ServerProvider by FakeServerProvider() {
            override val id: String = "fake_dup_details"
            override val displayName: String = "FakeSMB"
            override suspend fun fileDetails(
                session: ServerSession,
                itemId: String,
                season: Int?,
                episode: Int?,
            ): ServerItemFileDetails {
                fileDetailsCalls.incrementAndGet()
                return ServerItemFileDetails(
                    serverName = "Home NAS",
                    providerName = "SMB",
                    shareOrServerUrl = "smb://nas.local/Series",
                    libraryName = "Series",
                    libraryKind = ServerMediaKind.SERIES,
                    folderPaths = listOf("Series/Dark/1° Serie", "Series/Dark/2° Serie"),
                    displayTitle = "Dark",
                    parsedTitle = "Dark",
                    parsedYear = 2017,
                    tmdbMatched = true,
                    files = listOf(
                        ServerFileDetailEntry(fileName = "S01E01.mkv", relativePath = dupPath, sizeBytes = 1_048_576L, season = 1, episode = 1),
                        // Duplicate relativePath + season + episode MUST NOT crash LazyColumn key uniqueness.
                        ServerFileDetailEntry(fileName = "S01E01.mkv", relativePath = dupPath, sizeBytes = 1_048_576L, season = 1, episode = 1),
                        ServerFileDetailEntry(fileName = "S02E01.mkv", relativePath = "Series/Dark/2° Serie/S02E01.mkv", sizeBytes = 2_097_152L, season = 2, episode = 1),
                    ),
                )
            }
        }
        val conn = runBlocking {
            ServerProviders.registered.removeAll { it.id == customProvider.id }
            ServerProviders.registered += customProvider
            ServerRepository.connect(customProvider) {
                com.nuvio.app.features.servers.ServerSignIn(
                    address = "smb://nas.local/Series",
                    serverName = "Home NAS",
                    serverId = "nas-dup-test",
                    userId = "guest",
                    userName = "Guest",
                    token = "tok",
                )
            }
        }
        var dismissed = false
        try {
            val request = MediaFileDetailsRequest.ServerItem(
                ref = ServerItemRef(conn.id, "show-dark"),
            )
            compose.setContent {
                NuvioTheme {
                    MediaFileDetailsDialog(
                        request = request,
                        onDismiss = { dismissed = true },
                    )
                }
            }

            var loadedInUi = false
            for (attempt in 0 until 50) {
                compose.waitForIdle()
                if (compose.onAllNodes(androidx.compose.ui.test.hasText("Home NAS (SMB)"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                ) {
                    loadedInUi = true
                    break
                }
                Thread.sleep(20L)
                compose.mainClock.advanceTimeBy(50L)
            }
            assertTrue(loadedInUi, "MediaFileDetailsDialog should render loaded server details after async IO load")
            compose.mainClock.advanceTimeBy(300L)
            compose.waitForIdle()
            assertEquals(1, fileDetailsCalls.get(), "fileDetails should load once per request")

            compose.onNodeWithText("Home NAS (SMB)").fetchSemanticsNode()
            compose.onNodeWithText("Copy details").fetchSemanticsNode()
            compose.onNodeWithText("Close").assertIsFocused()
            compose.onNodeWithText("Close").performKeyInput {
                pressKey(Key.Enter)
            }
            compose.waitForIdle()
            assertTrue(dismissed, "Pressing Enter on Close should dismiss MediaFileDetailsDialog")
        } finally {
            ServerRepository.remove(conn.id)
            ServerProviders.registered.removeAll { it.id == customProvider.id }
        }
    }

    @Test
    fun shouldUseTabletDetailLayoutCoversAllAndroidTvResolutionsWhilePreservingLandscapePhones() {
        // Android TV resolutions: 960x540dp, 1280x720dp, 1920x1080dp, 854x480dp
        assertTrue(shouldUseTabletDetailLayout(960.dp, 540.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        assertTrue(shouldUseTabletDetailLayout(1280.dp, 720.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        assertTrue(shouldUseTabletDetailLayout(1920.dp, 1080.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        assertTrue(shouldUseTabletDetailLayout(854.dp, 480.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        assertTrue(shouldUseTabletDetailLayout(640.dp, 360.dp, isDesktopPlatform = false, isAndroidTvPlatform = true))
        // Tablets
        assertTrue(shouldUseTabletDetailLayout(800.dp, 1280.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        // Landscape phones (~360-390dp tall) stay on phone DetailHero
        assertFalse(shouldUseTabletDetailLayout(844.dp, 390.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        assertFalse(shouldUseTabletDetailLayout(800.dp, 360.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        // Portrait phones stay on phone DetailHero
        assertFalse(shouldUseTabletDetailLayout(411.dp, 891.dp, isDesktopPlatform = false, isAndroidTvPlatform = false))
        // Desktop uses DesktopDetailHero, not TabletDetailHero
        assertFalse(shouldUseTabletDetailLayout(1920.dp, 1080.dp, isDesktopPlatform = true, isAndroidTvPlatform = false))

        // Full-screen hero height and compact viewport thresholds
        assertEquals(540.dp, tabletDetailHeroMinHeight(540.dp))
        assertEquals(720.dp, tabletDetailHeroMinHeight(720.dp))
        assertEquals(1080.dp, tabletDetailHeroMinHeight(1080.dp))
        assertTrue(isCompactTabletHeroViewport(540.dp))
        assertTrue(isCompactTabletHeroViewport(600.dp))
        assertFalse(isCompactTabletHeroViewport(720.dp))
    }

    @Test
    fun tabletDetailHeroFillsFullTvViewportAndFocusesPlayWithoutScrollingActorsIntoView() {
        var measuredHeroHeightPx = 0
        var listStateRef: androidx.compose.foundation.lazy.LazyListState? = null
        var focusManagerRef: FocusManager? = null
        val sampleMeta = MetaDetails(
            id = "tt9990001",
            type = "movie",
            name = "Dune: Part Two",
            description = "Paul Atreides unites with Chani and the Fremen while seeking revenge against the conspirators who destroyed his family. ".repeat(4),
            genres = listOf("Sci-Fi", "Adventure", "Drama"),
            releaseInfo = "2024",
            runtime = "166 min",
            director = listOf("Denis Villeneuve"),
        )

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(960.dp, 540.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    val listState = rememberLazyListState()
                    listStateRef = listState
                    val detailContentRequester = remember { FocusRequester() }
                    val detailPrimaryFocusRequester = remember { FocusRequester() }
                    val primaryEntryKey = remember { Any() }
                    var primaryActionsAttached by remember { mutableStateOf(false) }
                    var primaryActionsHasFocus by remember { mutableStateOf(false) }

                    DisposableEffect(primaryEntryKey, primaryActionsAttached) {
                        if (primaryActionsAttached) {
                            ContentEntry.register(primaryEntryKey, detailPrimaryFocusRequester, priority = 1)
                        }
                        onDispose { ContentEntry.unregister(primaryEntryKey) }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(detailContentRequester, forScrollableContainer = true)
                            .zIndex(1f),
                    ) {
                        item(key = "hero") {
                            TabletDetailHero(
                                meta = sampleMeta,
                                showOverview = true,
                                showOverallRatings = false,
                                isMdbListActive = false,
                                horizontalPadding = 32.dp,
                                viewportHeight = 540.dp,
                                heroTrailerSourceUrl = null,
                                heroTrailerReady = false,
                                heroTrailerMuted = true,
                                onHeroTrailerMuteToggle = {},
                                onHeightChanged = { measuredHeroHeightPx = it },
                                actions = {
                                    DetailActionButtons(
                                        playLabel = "Play",
                                        playEnabled = true,
                                        secondaryActions = listOf(
                                            DetailSecondaryAction(
                                                label = "Add to Library",
                                                icon = Icons.Default.Add,
                                                onClick = {},
                                            ),
                                        ),
                                        actionsMenuLabel = "More actions",
                                        isTablet = true,
                                        primaryFocusRequester = detailPrimaryFocusRequester,
                                        onPrimaryFocusAttached = { primaryActionsAttached = it },
                                        onPrimaryFocusChanged = { focused ->
                                            primaryActionsHasFocus = focused
                                            ContentEntry.updateHasFocus(primaryEntryKey, focused)
                                        },
                                        onPlayClick = {},
                                    )
                                },
                            )
                        }
                        item(key = "actors") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(220.dp)
                                    .testTag("actors_section")
                                    .clickable {},
                            ) {
                                Text("Cast & Crew")
                            }
                        }
                    }

                    NuvioBackButton(
                        onClick = {},
                        contentDescription = "Back",
                        modifier = Modifier
                            .padding(start = 12.dp, top = 8.dp)
                            .zIndex(2f),
                    )
                }
            }
        }

        compose.waitForIdle()
        // Focus Back first so FocusPresence.hasAnyFocus is ALREADY true!
        compose.runOnIdle {
            focusManagerRef!!.moveFocus(FocusDirection.Next)
        }
        compose.waitForIdle()
        compose.runOnIdle {
            repeat(3) { focusManagerRef!!.moveFocus(FocusDirection.Up) }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()

        // ContentEntry.request() MUST move focus from Back directly onto Play (not falsely pass on Back!)
        compose.runOnIdle {
            assertTrue(ContentEntry.request(), "ContentEntry.request() must move focus onto Play even when Back holds focus")
        }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()

        // Hero fills the entire 540dp viewport, and focusing Play did NOT scroll actors into view!
        compose.runOnIdle {
            val state = checkNotNull(listStateRef)
            assertTrue(measuredHeroHeightPx > 0, "Hero height must be measured")
            assertEquals(0, state.firstVisibleItemIndex, "Hero must stay at top item 0")
            assertEquals(0, state.firstVisibleItemScrollOffset, "Focusing Play must not trigger BringIntoView scroll")
            val actorsVisible = state.layoutInfo.visibleItemsInfo.any { it.key == "actors" }
            assertFalse(actorsVisible, "Actors section must stay below the fold on initial full-screen hero")
        }
    }

    @Test
    fun contentEntryReturnsFalseWhenContainerHasNoFocusableChildrenEvenIfBackButtonIsFocused() {
        var focusManagerRef: FocusManager? = null
        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(640.dp, 360.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    // Empty container (simulates loading skeletons with no focusable descendants)
                    Box(modifier = Modifier.fillMaxSize().nuvioContentEntry()) {
                        Text("Loading...")
                    }
                    NuvioBackButton(
                        onClick = {},
                        contentDescription = "Back",
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").assertIsFocused()
        assertTrue(FocusPresence.hasAnyFocus)

        // Previously ContentEntry.request() returned TRUE here because FocusPresence.hasAnyFocus was true!
        compose.runOnIdle {
            assertFalse(
                ContentEntry.request(),
                "ContentEntry.request() must return false when entry itself did not gain focus",
            )
        }
    }

    @Test
    fun settingsSwitchRowInnerSwitchIsNotASecondFocusStop() {
        var focusManagerRef: FocusManager? = null
        var firstChecked by mutableStateOf(false)
        var secondChecked by mutableStateOf(true)

        compose.setContent {
            NuvioTheme {
                Column(
                    modifier = Modifier
                        .size(640.dp, 320.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    focusManagerRef = LocalFocusManager.current
                    SettingsSwitchRow(
                        title = "First Toggle",
                        description = "First description",
                        checked = firstChecked,
                        isTablet = true,
                        onCheckedChange = { firstChecked = it },
                    )
                    SettingsSwitchRow(
                        title = "Second Toggle",
                        description = "Second description",
                        checked = secondChecked,
                        isTablet = true,
                        onCheckedChange = { secondChecked = it },
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next)) }
        compose.waitForIdle()
        compose.onNodeWithText("First Toggle", useUnmergedTree = false).assertIsFocused()

        // Single Down press MUST move directly to Second Toggle (NOT get stuck on First Toggle's inner Switch!)
        compose.runOnIdle { assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Down)) }
        compose.waitForIdle()
        compose.onNodeWithText("Second Toggle", useUnmergedTree = false).assertIsFocused()
    }

    @Test
    fun shouldReusePendingOrLoadedSearchAvoidsWipingDebouncedResults() {
        assertTrue(shouldReusePendingOrLoadedSearch("matrix", "matrix", isLoading = false, hasSections = true))
        assertTrue(shouldReusePendingOrLoadedSearch("matrix", "matrix", isLoading = true, hasSections = false))
        assertFalse(shouldReusePendingOrLoadedSearch("matrix", "matrix", isLoading = false, hasSections = false))
        assertFalse(shouldReusePendingOrLoadedSearch("matri", "matrix", isLoading = false, hasSections = true))
        assertFalse(shouldReusePendingOrLoadedSearch(null, "matrix", isLoading = false, hasSections = true))
        assertFalse(shouldReusePendingOrLoadedSearch("matrix", "", isLoading = false, hasSections = true))
    }

    @Test
    fun tabletDetailHeroWithFullMetadataFitsCompact854x480TvWithoutScrollingActorsIntoView() {
        var listStateRef: androidx.compose.foundation.lazy.LazyListState? = null
        val sampleMeta = MetaDetails(
            id = "tt9990002",
            type = "movie",
            name = "Blade Runner 2049: Final Director's Cut",
            description = "Young Blade Runner K's discovery of a long-buried secret leads him to track down former Blade Runner Rick Deckard, who's been missing for thirty years. ".repeat(3),
            genres = listOf("Sci-Fi", "Thriller", "Mystery", "Drama"),
            releaseInfo = "2017",
            runtime = "164 min",
            imdbRating = "8.0",
            ageRating = "R",
            director = listOf("Denis Villeneuve"),
        )

        compose.setContent {
            NuvioTheme {
                Box(
                    modifier = Modifier
                        .size(854.dp, 480.dp)
                        .nuvioTrackFocusPresence(),
                ) {
                    val listState = rememberLazyListState()
                    listStateRef = listState
                    val detailPrimaryFocusRequester = remember { FocusRequester() }
                    val primaryEntryKey = remember { Any() }
                    var primaryActionsAttached by remember { mutableStateOf(false) }

                    DisposableEffect(primaryEntryKey, primaryActionsAttached) {
                        if (primaryActionsAttached) {
                            ContentEntry.register(primaryEntryKey, detailPrimaryFocusRequester, priority = 1)
                        }
                        onDispose { ContentEntry.unregister(primaryEntryKey) }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nuvioContentEntry(forScrollableContainer = true),
                    ) {
                        item(key = "hero") {
                            TabletDetailHero(
                                meta = sampleMeta,
                                showOverview = true,
                                showOverallRatings = true,
                                isMdbListActive = false,
                                horizontalPadding = 32.dp,
                                viewportHeight = 480.dp,
                                heroTrailerSourceUrl = null,
                                heroTrailerReady = false,
                                heroTrailerMuted = true,
                                onHeroTrailerMuteToggle = {},
                                onHeightChanged = {},
                                actions = {
                                    DetailActionButtons(
                                        playLabel = "Play",
                                        playEnabled = true,
                                        secondaryActions = listOf(
                                            DetailSecondaryAction(
                                                label = "Add to Library",
                                                icon = Icons.Default.Add,
                                                onClick = {},
                                            ),
                                        ),
                                        actionsMenuLabel = "More actions",
                                        isTablet = true,
                                        primaryFocusRequester = detailPrimaryFocusRequester,
                                        onPrimaryFocusAttached = { primaryActionsAttached = it },
                                        onPrimaryFocusChanged = { focused ->
                                            ContentEntry.updateHasFocus(primaryEntryKey, focused)
                                        },
                                        onPlayClick = {},
                                    )
                                },
                            )
                        }
                        item(key = "actors") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(220.dp)
                                    .clickable {},
                            ) {
                                Text("Actors Section")
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(ContentEntry.request()) }
        compose.waitForIdle()
        compose.onNodeWithText("Play", useUnmergedTree = false).assertIsFocused()
        compose.runOnIdle {
            val state = checkNotNull(listStateRef)
            assertEquals(0, state.firstVisibleItemIndex)
            assertEquals(0, state.firstVisibleItemScrollOffset, "Focusing Play at 854x480dp must not trigger BringIntoView scroll")
            assertFalse(state.layoutInfo.visibleItemsInfo.any { it.key == "actors" })
        }
    }
}
