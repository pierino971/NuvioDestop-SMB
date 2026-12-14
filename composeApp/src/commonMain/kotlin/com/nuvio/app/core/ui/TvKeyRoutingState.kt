package com.nuvio.app.core.ui

import kotlin.concurrent.Volatile

/**
 * Shared key-routing state for Android TV remote handling:
 * - Tracks nested IME editing gates (`isImeEditingActive`) so all keys pass straight through to the
 *   soft keyboard / text field while editing.
 * - Tracks overlapping consumed key-down keyCodes in a set (`consumedKeyCodes`) so every matching
 *   key-up is swallowed cleanly without double-clicks when two remote keys overlap.
 */
internal class TvKeyRoutingState {
    @Volatile
    private var imeEditingGateCount: Int = 0
    private val consumedKeyCodes = mutableSetOf<Int>()

    val isImeEditingActive: Boolean
        get() = imeEditingGateCount > 0

    fun setImeEditingGateActive(active: Boolean) {
        if (active) {
            imeEditingGateCount += 1
        } else {
            imeEditingGateCount = (imeEditingGateCount - 1).coerceAtLeast(0)
        }
    }

    fun markKeyConsumed(keyCode: Int) {
        consumedKeyCodes.add(keyCode)
    }

    fun consumeTrackedKeyUp(keyCode: Int): Boolean = consumedKeyCodes.remove(keyCode)

    /**
     * Evaluates the pre-dispatch decision for a raw key event:
     * - Returns `true` if a matching previously-consumed key-up was swallowed.
     * - Returns `false` if IME editing is active (meaning the bridge must pass the event through).
     * - Returns `null` when normal bridge handling should continue.
     */
    fun preDispatchDecision(isActionUp: Boolean, keyCode: Int): Boolean? {
        if (isActionUp && consumeTrackedKeyUp(keyCode)) {
            return true
        }
        if (isImeEditingActive) {
            return false
        }
        return null
    }

    fun reset() {
        imeEditingGateCount = 0
        consumedKeyCodes.clear()
    }
}
