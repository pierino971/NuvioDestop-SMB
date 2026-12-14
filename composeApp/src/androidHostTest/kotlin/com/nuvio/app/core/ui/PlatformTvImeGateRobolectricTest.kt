package com.nuvio.app.core.ui

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import kotlinx.coroutines.awaitCancellation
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

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlatformTvImeGateRobolectricTest {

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
    }

    @Test
    fun focusingSearchInputHoldsImeUntilOkPressedThenUnlocksStartsSessionAndDismissesOnBack() {
        var query by mutableStateOf("")
        var searchSubmits = 0
        var startedTextInputSessions = 0
        val inputRequester = FocusRequester()

        val outerObserver = PlatformTextInputInterceptor { _, _ ->
            startedTextInputSessions += 1
            awaitCancellation()
        }

        compose.setContent {
            NuvioTheme {
                InterceptPlatformTextInput(interceptor = outerObserver) {
                    PlatformTvImeGate {
                        Column(
                            modifier = Modifier
                                .size(960.dp, 540.dp)
                                .nuvioTrackFocusPresence(),
                        ) {
                            NuvioInputField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = "Search",
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(
                                    onSearch = {
                                        searchSubmits += 1
                                        PlatformVirtualKeyboard.hide()
                                    },
                                ),
                                modifier = Modifier
                                    .focusRequester(inputRequester)
                                    .testTag("tv_search_input"),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("tv_result_row")
                                    .clickable {},
                            ) {
                                Text("Result")
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()

        // 1. D-pad lands on Search input: text field is focused, but IME MUST NOT pop prematurely!
        compose.runOnIdle { inputRequester.requestFocus() }
        compose.waitForIdle()
        compose.onNodeWithTag("tv_search_input").assertIsFocused()
        assertFalse(
            AndroidTvNavigationBridge.isImeEditingActive,
            "Merely focusing search input via D-pad must keep IME locked until OK/Enter",
        )
        assertEquals(0, startedTextInputSessions, "Downstream platform IME must remain held while locked")

        // 2. Press OK (DirectionCenter Down + Up) -> unlocks gate, starts real platform IME session,
        //    sets isImeEditingActive = true, and swallows KeyUp without firing onSearch.
        compose.onNodeWithTag("tv_search_input").performKeyInput {
            pressKey(Key.DirectionCenter)
        }
        compose.waitForIdle()
        assertTrue(AndroidTvNavigationBridge.isImeEditingActive, "OK press must activate IME editing gate")
        assertTrue(PlatformVirtualKeyboard.isKeyboardActive, "PlatformVirtualKeyboard.isKeyboardActive must reflect active IME")
        assertEquals(1, startedTextInputSessions, "Unlocking must forward request to platform text input session")
        assertEquals(0, searchSubmits, "Unlocking OK KeyUp must not prematurely submit search")

        // 3. While IME editing is active, AndroidTvNavigationBridge passes D-pad / Back straight through.
        assertFalse(
            AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)),
        )
        assertFalse(
            AndroidTvNavigationBridge.handleUnhandledKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)),
        )

        // 4. Press Back -> locks gate and restores TV remote navigation immediately.
        compose.onNodeWithTag("tv_search_input").performKeyInput {
            pressKey(Key.Back)
        }
        compose.waitForIdle()
        assertFalse(AndroidTvNavigationBridge.isImeEditingActive, "Back must close IME editing gate cleanly")
        assertFalse(PlatformVirtualKeyboard.isKeyboardActive)

        // 5. Press Enter (Down + Up) on still-focused search bar -> re-opens IME cleanly without submitting!
        compose.onNodeWithTag("tv_search_input").performKeyInput {
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertTrue(AndroidTvNavigationBridge.isImeEditingActive, "Second Enter press must re-open IME cleanly")
        assertEquals(0, searchSubmits, "Unlocking Enter KeyUp must not prematurely submit search")

        // 6. Calling PlatformVirtualKeyboard.hide() locks the gate cleanly; show() unlocks it again.
        compose.runOnIdle { PlatformVirtualKeyboard.hide() }
        compose.waitForIdle()
        assertFalse(AndroidTvNavigationBridge.isImeEditingActive)

        compose.runOnIdle { PlatformVirtualKeyboard.show() }
        compose.waitForIdle()
        assertTrue(AndroidTvNavigationBridge.isImeEditingActive)
    }

    @Test
    fun unhandledUpAtTopOfScreenReachesTopBarEntry() {
        var focusManagerRef: FocusManager? = null

        compose.setContent {
            NuvioTheme {
                val topBarRequester = remember { FocusRequester() }
                val itemRequester = remember { FocusRequester() }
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
                    DisposableEffect(focusManagerRef) {
                        AndroidTvNavigationBridge.registerFocusManager(focusManagerRef)
                        onDispose { AndroidTvNavigationBridge.registerFocusManager(null) }
                    }
                    // Top bar placed horizontally offset so geometric Up from item_0 returns false
                    // and falls back to handleUnhandledKeyEvent -> TopBarEntry.request().
                    Box(
                        modifier = Modifier
                            .size(80.dp, 40.dp)
                            .nuvioTrackTopBarFocus()
                            .focusRequester(topBarRequester)
                            .testTag("top_nav_home")
                            .clickable {},
                    ) {
                        Text("Home")
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .focusRequester(itemRequester)
                            .testTag("content_item")
                            .clickable {},
                    ) {
                        Text("Content")
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(focusManagerRef!!.moveFocus(FocusDirection.Next))
        }
        compose.waitForIdle()
        // Focus content_item explicitly (moving Down or Next until content_item is focused)
        compose.runOnIdle {
            focusManagerRef!!.moveFocus(FocusDirection.Next)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("content_item").assertIsFocused()

        // Pressing Up via handleUnhandledKeyEvent at top of screen reaches TopBarEntry.
        compose.runOnIdle {
            assertTrue(
                AndroidTvNavigationBridge.handleUnhandledKeyEvent(
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP),
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("top_nav_home").assertIsFocused()
        assertTrue(TopBarFocus.hasFocus)
    }
}
