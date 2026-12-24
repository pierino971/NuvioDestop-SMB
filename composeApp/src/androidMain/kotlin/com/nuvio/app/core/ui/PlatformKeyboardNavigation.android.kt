package com.nuvio.app.core.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import com.nuvio.app.controller.ControllerDirection
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import com.nuvio.app.controller.XboxButton
import com.nuvio.app.features.player.PlayerControllerBridge
import java.lang.ref.WeakReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

internal interface TvImeGateController {
    fun unlockAndShowIme()
    fun lockAndHideIme()
}

private fun showAndroidSoftInput(view: View?, allowRetry: Boolean = true) {
    if (view == null) return
    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    val target = view.findFocus() ?: view
    if (!target.hasFocus()) {
        target.requestFocus()
    }
    // Use explicit flag `0` (NOT SHOW_IMPLICIT): on Android TV boxes with a 2.4 GHz USB remote
    // dongle or CEC remote, Android reports a hardware keyboard and silently ignores SHOW_IMPLICIT.
    val shown = imm.showSoftInput(target, 0)
    if (!shown && allowRetry) {
        view.postDelayed({ showAndroidSoftInput(view, allowRetry = false) }, 60L)
    }
}

private fun hideAndroidSoftInput(view: View?) {
    if (view == null) return
    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    imm.hideSoftInputFromWindow(view.windowToken, 0)
}

/**
 * Bridges Android TV / HDMI-CEC remote D-pad, OK/Enter, and remote shortcut key events from
 * [com.nuvio.app.MainActivity] into Compose's native 2D [FocusManager] and app-level remote
 * shortcuts, so the entire app is usable with only a TV remote (no mouse or pointer mode).
 */
internal object AndroidTvNavigationBridge {
    @Volatile
    private var rootFocusManager: FocusManager? = null

    @Volatile
    private var rootInputModeManager: InputModeManager? = null

    @Volatile
    private var rootComposeViewRef: WeakReference<View>? = null

    private val keyRoutingLock = Any()
    private val keyRoutingState = TvKeyRoutingState()

    internal val isImeEditingActive: Boolean
        get() = keyRoutingState.isImeEditingActive

    private val imeGateStack = mutableListOf<TvImeGateController>()

    @Volatile
    private var boundActivityRef: WeakReference<Activity>? = null

    private val androidVirtualKeyboardDelegate = object : PlatformVirtualKeyboard.Delegate {
        override val isKeyboardActive: Boolean
            get() = isImeEditingActive

        override fun show(fromAutoFocus: Boolean) {
            ControllerFocusEngine.clearFocus()
            val topGate = synchronized(imeGateStack) { imeGateStack.lastOrNull() }
            if (topGate != null) {
                topGate.unlockAndShowIme()
            } else {
                val activity = boundActivityRef?.get()
                val targetView = activity?.currentFocus ?: activity?.window?.decorView
                targetView?.post { showAndroidSoftInput(targetView) }
            }
        }

        override fun hide() {
            val gates = synchronized(imeGateStack) { imeGateStack.toList() }
            if (gates.isNotEmpty()) {
                gates.forEach { it.lockAndHideIme() }
            } else {
                setImeEditingGateActive(false)
                val activity = boundActivityRef?.get()
                hideAndroidSoftInput(activity?.currentFocus ?: activity?.window?.decorView)
            }
        }
    }

    internal fun bindActivity(activity: Activity) {
        boundActivityRef = WeakReference(activity)
        PlatformVirtualKeyboard.delegate = androidVirtualKeyboardDelegate
    }

    internal fun unbindActivity(activity: Activity) {
        if (boundActivityRef?.get() === activity) {
            boundActivityRef = null
            if (PlatformVirtualKeyboard.delegate === androidVirtualKeyboardDelegate) {
                PlatformVirtualKeyboard.delegate = null
            }
        }
    }

    internal fun registerImeGate(controller: TvImeGateController) {
        synchronized(imeGateStack) {
            imeGateStack.removeAll { it === controller }
            imeGateStack.add(controller)
        }
        if (PlatformVirtualKeyboard.delegate == null) {
            PlatformVirtualKeyboard.delegate = androidVirtualKeyboardDelegate
        }
    }

    internal fun unregisterImeGate(controller: TvImeGateController) {
        synchronized(imeGateStack) {
            imeGateStack.removeAll { it === controller }
        }
    }

    internal fun setImeEditingGateActive(active: Boolean) {
        val nowActive = synchronized(keyRoutingLock) {
            keyRoutingState.setImeEditingGateActive(active)
            keyRoutingState.isImeEditingActive
        }
        PlatformVirtualKeyboard.notifyKeyboardActiveChanged(nowActive)
    }

    internal fun registerFocusManager(focusManager: FocusManager?) {
        rootFocusManager = focusManager
    }

    internal fun registerInputModeHost(inputModeManager: InputModeManager?, view: View?) {
        rootInputModeManager = inputModeManager
        rootComposeViewRef = view?.let { WeakReference(it) }
    }

    internal fun ensureKeyboardInputMode() {
        val manager = rootInputModeManager ?: return
        if (manager.inputMode != InputMode.Keyboard) {
            runCatching { manager.requestInputMode(InputMode.Keyboard) }
            if (manager.inputMode != InputMode.Keyboard) {
                val view = rootComposeViewRef?.get()
                (view as? ViewTreeObserver.OnTouchModeChangeListener)?.onTouchModeChanged(false)
            }
        }
    }

    internal fun markKeyConsumed(keyCode: Int) {
        synchronized(keyRoutingLock) {
            keyRoutingState.markKeyConsumed(keyCode)
        }
    }

    internal fun consumeTrackedKeyUp(keyCode: Int): Boolean =
        synchronized(keyRoutingLock) {
            keyRoutingState.consumeTrackedKeyUp(keyCode)
        }

    internal fun resetStateForTest() {
        synchronized(keyRoutingLock) {
            keyRoutingState.reset()
        }
        synchronized(imeGateStack) {
            imeGateStack.clear()
        }
        rootFocusManager = null
        rootInputModeManager = null
        rootComposeViewRef = null
        PlatformVirtualKeyboard.notifyKeyboardActiveChanged(false)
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
        val preDecision = synchronized(keyRoutingLock) {
            keyRoutingState.preDispatchDecision(
                isActionUp = event.action == KeyEvent.ACTION_UP,
                keyCode = event.keyCode,
            )
        }
        if (preDecision != null) {
            return preDecision
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            return false
        }

        val isRepeat = event.repeatCount > 0
        val activeFocusManager = ComposePopupFocus.active ?: rootFocusManager

        // Select / OK / Enter: on Android TV, Compose owns focus across all screens so returning
        // false lets Compose natively activate the focused card/button/switch or unlock the TV
        // soft keyboard inside PlatformTvImeGate.
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A,
            -> {
                if (isRepeat) return false
                ControllerManager.notifyNavigationInput()
                ensureKeyboardInputMode()
                if (!ControllerFocusEngine.deferNavigationToCompose && ControllerManager.dispatchKeyboardSelect()) {
                    markKeyConsumed(event.keyCode)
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
                if (shortcutButton == XboxButton.Menu && !ControllerFocusEngine.deferNavigationToCompose) {
                    activeFocusManager?.clearFocus(force = true)
                }
                if (ControllerManager.dispatchKeyboardShortcut(shortcutButton)) {
                    markKeyConsumed(event.keyCode)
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
        ensureKeyboardInputMode()

        if (!ControllerFocusEngine.deferNavigationToCompose &&
            ControllerManager.dispatchKeyboardNavigation(direction)
        ) {
            markKeyConsumed(event.keyCode)
            return true
        }

        // If nothing holds Compose focus yet (e.g. first D-pad press after launch or tab change),
        // seed focus immediately into screen content so the very first remote press lands visibly.
        // Only consume the key if focus was actually acquired; otherwise let super.dispatchKeyEvent
        // and handleUnhandledKeyEvent proceed instead of swallowing every D-pad press forever.
        if (ComposePopupFocus.active == null && !FocusPresence.hasAnyFocus && activeFocusManager != null) {
            val seeded = ContentEntry.request() ||
                activeFocusManager.moveFocus(FocusDirection.Next) ||
                TopBarEntry.request()
            if (seeded || FocusPresence.hasAnyFocus) {
                markKeyConsumed(event.keyCode)
                return true
            }
        }

        // Let Compose's focused key handlers (sliders, text fields, onPreviewKeyEvent, native 2D
        // FocusManager) run first via super.dispatchKeyEvent. If Compose does not consume the D-pad
        // event (e.g. touch-mode TV boxes), MainActivity invokes handleUnhandledKeyEvent next.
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
        ensureKeyboardInputMode()
        val activeFocusManager = ComposePopupFocus.active ?: rootFocusManager ?: return false
        val composeDirection = when (direction) {
            ControllerDirection.Left -> FocusDirection.Left
            ControllerDirection.Right -> FocusDirection.Right
            ControllerDirection.Up -> FocusDirection.Up
            ControllerDirection.Down -> FocusDirection.Down
        }
        if (activeFocusManager.moveFocus(composeDirection)) {
            markKeyConsumed(event.keyCode)
            return true
        }
        // Pressing Down from the floating Top Navigation Bar enters active tab content even when
        // the centered nav bar does not directly align above the first focusable item.
        if (TopBarFocus.hasFocus &&
            direction == ControllerDirection.Down &&
            ComposePopupFocus.active == null
        ) {
            if (ContentEntry.request()) {
                markKeyConsumed(event.keyCode)
                return true
            }
            activeFocusManager.clearFocus(force = true)
            if (activeFocusManager.moveFocus(FocusDirection.Next)) {
                markKeyConsumed(event.keyCode)
                return true
            }
            if (!FocusPresence.hasAnyFocus) {
                TopBarEntry.request()
            }
        }
        if (!PlayerControllerBridge.isPlayerActive &&
            !TopBarFocus.hasFocus &&
            direction == ControllerDirection.Up &&
            ComposePopupFocus.active == null &&
            ControllerFocusEngine.isActivePageAtTopItem() &&
            TopBarEntry.request()
        ) {
            ControllerFocusEngine.scrollActivePageToTop()
            markKeyConsumed(event.keyCode)
            return true
        }
        if (!PlayerControllerBridge.isPlayerActive &&
            ComposePopupFocus.active == null &&
            (direction == ControllerDirection.Up || direction == ControllerDirection.Down) &&
            ControllerFocusEngine.scrollActivePage(down = direction == ControllerDirection.Down)
        ) {
            markKeyConsumed(event.keyCode)
            return true
        }
        // Pressing Up at the very top of a root tab (after the page cannot scroll further up)
        // reaches the floating Top Navigation Bar so a 5-button TV/CEC remote can always switch tabs.
        if (!PlayerControllerBridge.isPlayerActive &&
            !TopBarFocus.hasFocus &&
            direction == ControllerDirection.Up &&
            ComposePopupFocus.active == null &&
            TopBarEntry.request()
        ) {
            markKeyConsumed(event.keyCode)
            return true
        }
        if (ComposePopupFocus.active == null && !FocusPresence.hasAnyFocus) {
            val recovered = ContentEntry.request() ||
                TopBarEntry.request() ||
                activeFocusManager.moveFocus(FocusDirection.Next)
            if (recovered || FocusPresence.hasAnyFocus) {
                markKeyConsumed(event.keyCode)
                return true
            }
        }
        return false
    }
}

@Composable
actual fun PlatformKeyboardNavigationHost() {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val inputModeManager = LocalInputModeManager.current
    val view = LocalView.current

    DisposableEffect(focusManager, inputModeManager, view) {
        AndroidTvNavigationBridge.registerFocusManager(focusManager)
        AndroidTvNavigationBridge.registerInputModeHost(inputModeManager, view)
        onDispose {
            AndroidTvNavigationBridge.registerFocusManager(null)
            AndroidTvNavigationBridge.registerInputModeHost(null, null)
        }
    }

    // On Android TV / Leanback devices, activate TV remote navigation immediately at launch so
    // focus rings and initial focus are ready without requiring a mouse or keyboard.
    LaunchedEffect(context) {
        if (AndroidTvNavigationBridge.isAndroidTvDevice(context)) {
            ControllerManager.notifyNavigationInput()
            AndroidTvNavigationBridge.ensureKeyboardInputMode()
        }
    }

    // Re-seed focus after route/tab transitions while navigating with a TV remote / D-pad.
    // Never interferes with touch-only phone/tablet users (isNavigationActive stays false).
    LaunchedEffect(focusManager) {
        ControllerFocusEngine.routeGeneration.collectLatest {
            delay(180)
            if (!ControllerManager.isNavigationActive.value) return@collectLatest
            if (ComposePopupFocus.active != null) return@collectLatest
            // Keep focus on the Top Bar while gliding Left/Right across tabs.
            if (TopBarFocus.hasFocus) return@collectLatest
            if (ControllerFocusEngine.hasInteractiveContent && !ControllerFocusEngine.deferNavigationToCompose) {
                if (ControllerFocusEngine.focusedNodeId.value == null) {
                    ControllerFocusEngine.ensureValidFocus()
                }
            } else if (!FocusPresence.hasAnyFocus) {
                repeat(4) {
                    if (ContentEntry.request()) return@collectLatest
                    withFrameNanos { }
                }
                if (!FocusPresence.hasAnyFocus && !TopBarFocus.hasFocus) {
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
    val view = LocalView.current
    val density = LocalDensity.current
    val isImeVisible = WindowInsets.ime.getBottom(density) > 0
    var activeInputSessions by remember { mutableIntStateOf(0) }
    var imeUnlocked by remember { mutableStateOf(false) }
    var sawImeVisibleDuringUnlock by remember { mutableStateOf(false) }
    val consumedKeyDownKeys = remember { mutableSetOf<Key>() }
    val isNavigationActive by ControllerManager.isNavigationActive.collectAsState()

    // Prevent an earlier touch/air-mouse tap on a non-text area from leaving imeUnlocked stuck
    // true when the user resumes D-pad remote navigation.
    LaunchedEffect(isNavigationActive, activeInputSessions) {
        if (isNavigationActive && activeInputSessions == 0 && imeUnlocked) {
            imeUnlocked = false
            sawImeVisibleDuringUnlock = false
        }
    }

    val isEditing = activeInputSessions > 0 && imeUnlocked
    DisposableEffect(isEditing) {
        if (isEditing) {
            AndroidTvNavigationBridge.setImeEditingGateActive(true)
            onDispose { AndroidTvNavigationBridge.setImeEditingGateActive(false) }
        } else {
            onDispose { }
        }
    }

    // When Android's system IME window closes after having been shown (e.g. system Back or Hide
    // button on TV keyboard), reset imeUnlocked so D-pad navigation resumes immediately.
    LaunchedEffect(imeUnlocked, isImeVisible) {
        if (!imeUnlocked) {
            sawImeVisibleDuringUnlock = false
        } else if (isImeVisible) {
            sawImeVisibleDuringUnlock = true
        } else if (sawImeVisibleDuringUnlock) {
            sawImeVisibleDuringUnlock = false
            imeUnlocked = false
        }
    }

    fun unlockAndShowIme() {
        ControllerFocusEngine.clearFocus()
        imeUnlocked = true
        keyboardController?.show()
        view.post {
            keyboardController?.show()
            showAndroidSoftInput(view)
        }
    }

    fun lockAndHideIme() {
        imeUnlocked = false
        sawImeVisibleDuringUnlock = false
        keyboardController?.hide()
        hideAndroidSoftInput(view)
    }

    val gateController = remember(keyboardController, view) {
        object : TvImeGateController {
            override fun unlockAndShowIme() = unlockAndShowIme()
            override fun lockAndHideIme() = lockAndHideIme()
        }
    }
    DisposableEffect(gateController) {
        AndroidTvNavigationBridge.registerImeGate(gateController)
        onDispose { AndroidTvNavigationBridge.unregisterImeGate(gateController) }
    }

    val interceptor = remember(keyboardController, view) {
        PlatformTextInputInterceptor { request, nextHandler ->
            activeInputSessions += 1
            try {
                if (ControllerManager.isNavigationActive.value && !imeUnlocked) {
                    keyboardController?.hide()
                    hideAndroidSoftInput(view)
                    snapshotFlow { imeUnlocked || !ControllerManager.isNavigationActive.value }.first { it }
                }
                if (imeUnlocked) {
                    ControllerFocusEngine.clearFocus()
                    view.post {
                        keyboardController?.show()
                        showAndroidSoftInput(view)
                    }
                }
                nextHandler.startInputMethod(request)
            } finally {
                activeInputSessions = (activeInputSessions - 1).coerceAtLeast(0)
                if (activeInputSessions == 0) {
                    imeUnlocked = false
                    sawImeVisibleDuringUnlock = false
                    keyboardController?.hide()
                    hideAndroidSoftInput(view)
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
                if (keyEvent.type == KeyEventType.KeyUp) {
                    return@onPreviewKeyEvent consumedKeyDownKeys.remove(keyEvent.key)
                }
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (keyEvent.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (activeInputSessions > 0 && !imeUnlocked) {
                            consumedKeyDownKeys.add(keyEvent.key)
                            unlockAndShowIme()
                            true
                        } else {
                            false
                        }
                    }
                    Key.Escape, Key.Back -> {
                        if (imeUnlocked && activeInputSessions > 0) {
                            consumedKeyDownKeys.add(keyEvent.key)
                            lockAndHideIme()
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
