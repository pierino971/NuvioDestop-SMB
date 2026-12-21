package com.nuvio.app.core.ui

import android.view.KeyEvent
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerGlobalHandlers
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidTvNavigationBridgeTest {

    @Before
    fun setUp() {
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = true
        FocusPresence.hasAnyFocus = true
    }

    @After
    fun tearDown() {
        ControllerFocusEngine.unregisterGlobalHandlers("test_bridge_handlers")
        AndroidTvNavigationBridge.resetStateForTest()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = false
        PlatformVirtualKeyboard.delegate = null
    }

    @Test
    fun imeEditingActivePassesAllKeyEventsStraightThrough() {
        var menuTriggered = 0
        var searchTriggered = 0
        ControllerFocusEngine.registerGlobalHandlers(
            key = "test_bridge_handlers",
            handlers = ControllerGlobalHandlers(
                onMenuButton = { menuTriggered++; true },
                onActionY = { searchTriggered++; true },
            ),
        )

        AndroidTvNavigationBridge.setImeEditingGateActive(true)
        assertTrue(AndroidTvNavigationBridge.isImeEditingActive)

        // D-pad, Enter, Menu, Search, Back/Escape must all pass through untouched while editing.
        val keys = listOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SEARCH,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ESCAPE,
        )
        keys.forEach { keyCode ->
            assertFalse(
                AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode)),
                "handleKeyEvent must return false for keyCode=$keyCode while isImeEditingActive",
            )
            assertFalse(
                AndroidTvNavigationBridge.handleUnhandledKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode)),
                "handleUnhandledKeyEvent must return false for keyCode=$keyCode while isImeEditingActive",
            )
        }
        assertEquals(0, menuTriggered)
        assertEquals(0, searchTriggered)

        // Once editing closes, shortcut keys work again.
        AndroidTvNavigationBridge.setImeEditingGateActive(false)
        assertFalse(AndroidTvNavigationBridge.isImeEditingActive)
        assertTrue(AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SEARCH)))
        assertEquals(1, searchTriggered)
    }

    @Test
    fun overlappingConsumedKeysTrackIndependentKeyUpsWithoutDoubleClick() {
        var menuCount = 0
        var searchCount = 0
        ControllerFocusEngine.registerGlobalHandlers(
            key = "test_bridge_handlers",
            handlers = ControllerGlobalHandlers(
                onMenuButton = { menuCount++; true },
                onActionY = { searchCount++; true },
            ),
        )

        // Overlapping presses: Key1 DOWN -> Key2 DOWN -> Key1 UP -> Key2 UP.
        assertTrue(AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
        assertTrue(AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SEARCH)))
        assertEquals(1, menuCount)
        assertEquals(1, searchCount)

        // Previously single-slot consumedKeyCode dropped KEYCODE_MENU here and let ACTION_UP leak!
        assertTrue(
            AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)),
            "First overlapping key's ACTION_UP must still be consumed",
        )
        assertTrue(
            AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SEARCH)),
            "Second overlapping key's ACTION_UP must also be consumed",
        )
        // Subsequent stray ACTION_UP is no longer tracked.
        assertFalse(AndroidTvNavigationBridge.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)))
    }

    @Test
    fun platformVirtualKeyboardDelegateUnlocksTopmostGateAndLocksAllOnHide() {
        var rootUnlocks = 0
        var rootLocks = 0
        var sheetUnlocks = 0
        var sheetLocks = 0

        val rootGate = object : TvImeGateController {
            override fun unlockAndShowIme() { rootUnlocks++ }
            override fun lockAndHideIme() { rootLocks++ }
        }
        val sheetGate = object : TvImeGateController {
            override fun unlockAndShowIme() { sheetUnlocks++ }
            override fun lockAndHideIme() { sheetLocks++ }
        }

        AndroidTvNavigationBridge.registerImeGate(rootGate)
        AndroidTvNavigationBridge.registerImeGate(sheetGate)

        // Showing keyboard targets the topmost active gate (e.g., modal bottom sheet over root).
        PlatformVirtualKeyboard.show()
        assertEquals(0, rootUnlocks)
        assertEquals(1, sheetUnlocks)

        // Hiding keyboard locks all registered gates.
        PlatformVirtualKeyboard.hide()
        assertEquals(1, rootLocks)
        assertEquals(1, sheetLocks)

        // Unregistering sheet gate returns ownership to root gate.
        AndroidTvNavigationBridge.unregisterImeGate(sheetGate)
        PlatformVirtualKeyboard.show()
        assertEquals(1, rootUnlocks)
        assertEquals(1, sheetUnlocks)

        // isKeyboardActive and isKeyboardActiveFlow both mirror AndroidTvNavigationBridge.isImeEditingActive.
        assertFalse(PlatformVirtualKeyboard.isKeyboardActive)
        assertFalse(PlatformVirtualKeyboard.isKeyboardActiveFlow.value)
        AndroidTvNavigationBridge.setImeEditingGateActive(true)
        assertTrue(PlatformVirtualKeyboard.isKeyboardActive)
        assertTrue(PlatformVirtualKeyboard.isKeyboardActiveFlow.value)
        AndroidTvNavigationBridge.setImeEditingGateActive(false)
        assertFalse(PlatformVirtualKeyboard.isKeyboardActive)
        assertFalse(PlatformVirtualKeyboard.isKeyboardActiveFlow.value)
    }
}
