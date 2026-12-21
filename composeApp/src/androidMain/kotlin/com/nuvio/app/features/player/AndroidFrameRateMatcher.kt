package com.nuvio.app.features.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlin.math.abs

private const val AFR_TAG = "NuvioAFR"

/**
 * Matches the Android TV display refresh rate to the playing video's frame rate on API 23+
 * (including Android 9 / Amlogic boxes) via [android.view.WindowManager.LayoutParams.preferredDisplayModeId],
 * and optionally hints [Surface.setFrameRate] on API 30+. Always restores the original mode on [restore].
 */
internal class AndroidFrameRateMatcher(
    private val activity: Activity,
) {
    private var originalPreferredDisplayModeId: Int? = null
    private var lastAppliedModeId: Int? = null
    private var lastAppliedFps: Float? = null
    private var lastHintedSurface: Surface? = null

    fun applyFrameRate(videoFps: Float, surface: Surface? = null): Boolean {
        if (!videoFps.isFinite() || videoFps < 10f || videoFps > 120f) return false
        val previousFps = lastAppliedFps
        val surfaceAlreadyHinted = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || surface === lastHintedSurface
        if (previousFps != null && abs(previousFps - videoFps) < 0.01f && surfaceAlreadyHinted) {
            return false
        }
        return runCatching {
            var changed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val display = resolveDisplay(activity)
                val activeMode = display?.mode
                val supportedModes = display?.supportedModes?.toList().orEmpty()
                if (activeMode != null && supportedModes.isNotEmpty()) {
                    val activeCandidate = activeMode.toCandidate()
                    val best = selectBestDisplayMode(
                        videoFps = videoFps,
                        activeMode = activeCandidate,
                        supportedModes = supportedModes.map { it.toCandidate() },
                    )
                    if (best != null && best.modeId != lastAppliedModeId) {
                        val window = activity.window
                        val attrs = window?.attributes
                        if (window != null && attrs != null) {
                            if (best.modeId == activeCandidate.modeId && attrs.preferredDisplayModeId == 0) {
                                // Already running at the best refresh rate (e.g. system/slimboxTV AFR);
                                // avoid touching WindowManager attributes needlessly.
                                lastAppliedModeId = best.modeId
                            } else {
                                if (originalPreferredDisplayModeId == null) {
                                    originalPreferredDisplayModeId = attrs.preferredDisplayModeId
                                }
                                if (best.modeId != activeCandidate.modeId || attrs.preferredDisplayModeId != best.modeId) {
                                    attrs.preferredDisplayModeId = best.modeId
                                    window.attributes = attrs
                                    lastAppliedModeId = best.modeId
                                    changed = true
                                    Log.i(
                                        AFR_TAG,
                                        "Switched display mode ${activeCandidate.refreshRateHz}Hz -> ${best.refreshRateHz}Hz " +
                                            "(modeId=${best.modeId}) for videoFps=$videoFps",
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surface != null && surface.isValid) {
                surface.setFrameRate(videoFps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                lastHintedSurface = surface
                changed = true
            }
            lastAppliedFps = videoFps
            changed
        }.onFailure { error ->
            Log.w(AFR_TAG, "Failed applying AFR for videoFps=$videoFps: ${error.message}")
        }.getOrDefault(false)
    }

    fun restore() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lastHintedSurface?.takeIf { it.isValid }?.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
            lastHintedSurface = null
            val savedModeId = originalPreferredDisplayModeId
            if (savedModeId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val window = activity.window
                val attrs = window?.attributes
                if (window != null && attrs != null && attrs.preferredDisplayModeId != savedModeId) {
                    attrs.preferredDisplayModeId = savedModeId
                    window.attributes = attrs
                    Log.i(AFR_TAG, "Restored preferredDisplayModeId=$savedModeId")
                }
            }
        }.onFailure { error ->
            Log.w(AFR_TAG, "Failed restoring display mode: ${error.message}")
        }
        originalPreferredDisplayModeId = null
        lastAppliedModeId = null
        lastAppliedFps = null
    }

    private fun resolveDisplay(activity: Activity): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager?.defaultDisplay
        }

    private fun Display.Mode.toCandidate(): DisplayModeCandidate = DisplayModeCandidate(
        modeId = modeId,
        physicalWidth = physicalWidth,
        physicalHeight = physicalHeight,
        refreshRateHz = refreshRate,
    )
}

internal fun Activity.activeDisplayRefreshRateHz(): Float? = runCatching {
    val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display
    } else {
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay
    } ?: return null
    val rate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        display.mode?.refreshRate ?: display.refreshRate
    } else {
        display.refreshRate
    }
    rate.takeIf { it.isFinite() && it > 0f }
}.getOrNull()
