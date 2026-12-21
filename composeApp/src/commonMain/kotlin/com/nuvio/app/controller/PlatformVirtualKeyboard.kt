/*
 * Ported from NuvioDeck (https://github.com/kllakm/NuvioDeck), GPLv3.
 */
package com.nuvio.app.controller

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

/**
 * Platform hook for an on-screen keyboard.
 *
 * The desktop build has no reliable cross-platform OSK integration, so this default implementation
 * only tracks state. A platform may replace [delegate] with a real keyboard later.
 */
object PlatformVirtualKeyboard {
    interface Delegate {
        fun show(fromAutoFocus: Boolean)
        fun hide()
        val isKeyboardActive: Boolean
    }

    private val _isKeyboardActiveFlow = MutableStateFlow(false)
    val isKeyboardActiveFlow: StateFlow<Boolean> = _isKeyboardActiveFlow.asStateFlow()

    @Volatile
    var delegate: Delegate? = null
        set(value) {
            field = value
            _isKeyboardActiveFlow.value = value?.isKeyboardActive ?: false
        }

    var isKeyboardActive: Boolean
        get() = delegate?.isKeyboardActive ?: _isKeyboardActiveFlow.value
        set(value) {
            _isKeyboardActiveFlow.value = value
        }

    internal fun notifyKeyboardActiveChanged(active: Boolean) {
        _isKeyboardActiveFlow.value = active
    }

    fun show(fromAutoFocus: Boolean = false) {
        delegate?.show(fromAutoFocus)
    }

    fun hide() {
        delegate?.hide()
    }

    fun registerInputFocusRestorer(restorer: (() -> Unit)?) {
        // No OSK on this platform yet; the restorer is unused.
    }
}
