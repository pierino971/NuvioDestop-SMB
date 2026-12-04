package com.nuvio.app.features.details

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.ui.ContentEntry
import com.nuvio.app.core.ui.FocusPresence
import com.nuvio.app.core.ui.NuvioBackButton
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.nuvioContentEntry
import com.nuvio.app.core.ui.nuvioTrackFocusPresence
import com.nuvio.app.features.details.components.DetailActionButtons
import com.nuvio.app.features.details.components.DetailSecondaryAction
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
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
                            .nuvioContentEntry(detailContentRequester)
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

        // 4. Press RIGHT from Play -> reaches More actions; Enter expands secondary action
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Right), "Right from Play should move to More actions")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("More actions").assertIsFocused()

        compose.onNodeWithContentDescription("More actions").performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()

        // Left from More actions reaches expanded "Add to Library" action and activates it
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left), "Left from More actions should reach Add to Library")
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Add to Library").assertIsFocused()
        compose.onNodeWithContentDescription("Add to Library").performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(1, saveClicked, "Pressing Enter on Add to Library should invoke onClick")

        // Left again returns to Play and Enter activates Play
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Left), "Left from Add to Library should return to Play")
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
                                .nuvioContentEntry()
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
}
