package com.nuvio.app.core.ui

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import com.nuvio.app.controller.ControllerDirection
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerFocusZone
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.XboxButton
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Bridges Android TV / HDMI-CEC remote D-pad, OK/Enter, and remote shortcut key events from
 * [com.nuvio.app.MainActivity] into Nuvio's spatial focus engine ([ControllerFocusEngine]) and
 * Compose's [FocusManager], so the entire app is usable with only a TV remote (no mouse or keyboard).
 */
internal object AndroidTvNavigationBridge {
    @Volatile
    private var rootFocusManager: FocusManager? = null

    private val imeEditingGateCount = AtomicInteger(0)

    internal val isImeEditingActive: Boolean
        get() = imeEditingGateCount.get() > 0

    private var consumedKeyCode: Int? = null

    internal fun setImeEditingGateActive(active: Boolean) {
        if (active) {
            imeEditingGateCount.incrementAndGet()
        } else {
            imeEditingGateCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }

    internal fun registerFocusManager(focusManager: FocusManager?) {
        rootFocusManager = focusManager
    }

    internal fun isAndroidTvDevice(context: Context): Boolean {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            return true
        }
        return runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
    }

    internal fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && consumedKeyCode == event.keyCode) {
            consumedKeyCode = null
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            return false
        }

        val isRepeat = event.repeatCount > 0
        val activeFocusManager = ComposePopupFocus.active ?: rootFocusManager

        // Select / OK / Enter activates the spatially focused node (Home, Library, Catalog, Top Nav,
        // Overlays). When no spatial node is focused, return false so Compose natively clicks the
        // Compose-focused button/switch/chip or opens the TV soft keyboard on an OutlinedTextField.
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A,
            -> {
                if (isRepeat) return false
                ControllerManager.notifyNavigationInput()
                if (ControllerManager.dispatchKeyboardSelect()) {
                    consumedKeyCode = event.keyCode
                    return true
                }
                return false
            }
        }

        // HDMI-CEC / TV remote shortcut keys (Menu -> Top Nav, Search, Channel/L1/R1 -> Tabs, Info -> Options).
        if (!isRepeat) {
            val shortcutButton = when (event.keyCode) {
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_GUIDE,
                -> XboxButton.Menu
                KeyEvent.KEYCODE_SEARCH -> XboxButton.Y
                KeyEvent.KEYCODE_CHANNEL_UP,
                KeyEvent.KEYCODE_PAGE_UP,
                KeyEvent.KEYCODE_BUTTON_L1,
                -> XboxButton.LB
                KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_BUTTON_R1,
                -> XboxButton.RB
                KeyEvent.KEYCODE_INFO,
                KeyEvent.KEYCODE_BUTTON_X,
                -> XboxButton.X
                KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_BUTTON_B,
                -> XboxButton.B
                else -> null
            }
            if (shortcutButton != null) {
                if (shortcutButton == XboxButton.Menu) {
                    activeFocusManager?.clearFocus(force = true)
                }
                if (ControllerManager.dispatchKeyboardShortcut(shortcutButton)) {
                    consumedKeyCode = event.keyCode
                    return true
                }
            }
        }

        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> ControllerDirection.Left
            KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerDirection.Right
            KeyEvent.KEYCODE_DPAD_UP -> ControllerDirection.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> ControllerDirection.Down
            else -> return false
        }

        ControllerManager.notifyNavigationInput()

        val wasFocusedInNavBar =
            ControllerFocusEngine.focusedNodeSnapshot.value?.zone == ControllerFocusZone.Navigation

        // 1. Spatial focus engine owns Home shelves, Library toolbar/grid, Catalogs, Top Nav bar,
        // and PosterZoomActionOverlay.
        if (ControllerManager.dispatchKeyboardNavigation(direction)) {
            consumedKeyCode = event.keyCode
            return true
        }

        // 2. Pressing Down from Top Navigation Bar on a Compose-driven tab (e.g., Settings or Search)
        // hands focus smoothly from the Top Nav pill down into Compose content.
        if (wasFocusedInNavBar && direction == ControllerDirection.Down && activeFocusManager != null) {
            ControllerFocusEngine.clearFocus()
            activeFocusManager.clearFocus(force = true)
            if (!ContentEntry.request()) {
                activeFocusManager.moveFocus(FocusDirection.Next)
            }
            consumedKeyCode = event.keyCode
            return true
        }

        // 3. On Compose-driven screens (Details, Streams, Settings, Search, Media Servers):
        // if nothing holds Compose focus yet, seed focus immediately so the very first D-pad press works.
        if (ComposePopupFocus.active == null && !FocusPresence.hasAnyFocus && activeFocusManager != null) {
            activeFocusManager.clearFocus(force = true)
            if (!ContentEntry.request()) {
                activeFocusManager.moveFocus(FocusDirection.Next)
            }
            consumedKeyCode = event.keyCode
            return true
        }

        // 4. Let Android Compose's own focused key handlers (sliders, text fields, custom
        // onKeyEvent/onPreviewKeyEvent) run first via super.dispatchKeyEvent. If Compose does not
        // consume the D-pad key, MainActivity calls handleUnhandledKeyEvent to drive FocusManager
        // directional movement and page scrolling reliably even in touch mode.
        return false
    }

    internal fun handleUnhandledKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) {
            return false
        }
        // When the user explicitly unlocked a text field for editing, let Android's native
        // text cursor and soft keyboard keep ownership of directional keys.
        if (isImeEditingActive) {
            return false
        }
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> ControllerDirection.Left
            KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerDirection.Right
            KeyEvent.KEYCODE_DPAD_UP -> ControllerDirection.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> ControllerDirection.Down
            else -> return false
        }
        val activeFocusManager = ComposePopupFocus.active ?: rootFocusManager ?: return false
        val composeDirection = when (direction) {
            ControllerDirection.Left -> FocusDirection.Left
            ControllerDirection.Right -> FocusDirection.Right
            ControllerDirection.Up -> FocusDirection.Up
            ControllerDirection.Down -> FocusDirection.Down
        }
        if (activeFocusManager.moveFocus(composeDirection)) {
            consumedKeyCode = event.keyCode
            return true
        }
        // Pressing Up at the very top of a Compose-driven root tab (Settings/Search) returns
        // focus to the Top Navigation Bar so a 5-button CEC remote can switch tabs.
        if (direction == ControllerDirection.Up &&
            !ControllerFocusEngine.hasInteractiveContent &&
            !ControllerFocusEngine.deferNavigationToCompose &&
            ComposePopupFocus.active == null &&
            ControllerManager.dispatchKeyboardShortcut(XboxButton.Menu)
        ) {
            activeFocusManager.clearFocus(force = true)
            consumedKeyCode = event.keyCode
            return true
        }
        if (ComposePopupFocus.active == null &&
            (direction == ControllerDirection.Up || direction == ControllerDirection.Down) &&
            ControllerFocusEngine.scrollActivePage(down = direction == ControllerDirection.Down)
        ) {
            consumedKeyCode = event.keyCode
            return true
        }
        return false
    }
}

@Composable
actual fun PlatformKeyboardNavigationHost() {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current

    DisposableEffect(focusManager) {
        AndroidTvNavigationBridge.registerFocusManager(focusManager)
        onDispose {
            AndroidTvNavigationBridge.registerFocusManager(null)
        }
    }

    // On Android TV / Leanback devices, activate TV remote navigation immediately at launch so
    // focus rings and initial focus are ready without requiring a mouse or keyboard.
    LaunchedEffect(context) {
        if (AndroidTvNavigationBridge.isAndroidTvDevice(context)) {
            ControllerManager.notifyNavigationInput()
        }
    }

    // Re-seed focus after route/tab transitions while navigating with a TV remote / D-pad.
    // Never interferes with touch-only phone/tablet users (isNavigationActive stays false).
    LaunchedEffect(focusManager) {
        ControllerFocusEngine.routeGeneration.collect {
            delay(180)
            if (!ControllerManager.isNavigationActive.value) return@collect
            if (ControllerFocusEngine.hasInteractiveContent && !ControllerFocusEngine.deferNavigationToCompose) {
                if (ControllerFocusEngine.focusedNodeId.value == null) {
                    ControllerFocusEngine.ensureValidFocus()
                }
            } else if (!FocusPresence.hasAnyFocus) {
                focusManager.clearFocus(force = true)
                if (!ContentEntry.request()) {
                    focusManager.moveFocus(FocusDirection.Next)
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun PlatformTvImeGate(content: @Composable () -> Unit) {
    val keyboardController = LocalSoftwareKeyboardController.current
    var activeInputSessions by remember { mutableIntStateOf(0) }
    var imeUnlocked by remember { mutableStateOf(false) }

    val isEditing = activeInputSessions > 0 && imeUnlocked
    DisposableEffect(isEditing) {
        if (isEditing) {
            AndroidTvNavigationBridge.setImeEditingGateActive(true)
            onDispose { AndroidTvNavigationBridge.setImeEditingGateActive(false) }
        } else {
            onDispose { }
        }
    }

    val interceptor = remember(keyboardController) {
        PlatformTextInputInterceptor { request, nextHandler ->
            activeInputSessions += 1
            try {
                if (ControllerManager.isNavigationActive.value && !imeUnlocked) {
                    keyboardController?.hide()
                    snapshotFlow { imeUnlocked || !ControllerManager.isNavigationActive.value }.first { it }
                }
                nextHandler.startInputMethod(request)
            } finally {
                activeInputSessions = (activeInputSessions - 1).coerceAtLeast(0)
                if (activeInputSessions == 0) {
                    imeUnlocked = false
                    keyboardController?.hide()
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed && !it.previousPressed }) {
                            // Touch or air-mouse click on a field should open IME immediately.
                            imeUnlocked = true
                        }
                    }
                }
            }
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (keyEvent.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (activeInputSessions > 0 && !imeUnlocked) {
                            imeUnlocked = true
                            true
                        } else {
                            false
                        }
                    }
                    Key.Escape, Key.Back -> {
                        if (imeUnlocked && activeInputSessions > 0) {
                            imeUnlocked = false
                            keyboardController?.hide()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            },
    ) {
        InterceptPlatformTextInput(interceptor = interceptor) {
            content()
        }
    }
}
