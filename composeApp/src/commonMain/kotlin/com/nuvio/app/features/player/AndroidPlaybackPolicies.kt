package com.nuvio.app.features.player

import kotlin.math.abs
import kotlin.math.max

internal const val ANDROID_API_O = 26
internal const val ANDROID_API_P = 28

internal data class DisplayModeCandidate(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRateHz: Float,
)

/**
 * Selects the best same-resolution display mode for [videoFps]:
 * 1. Exact refresh-rate match (within max(0.05 Hz, 0.12% of videoFps), preferring the closest rate
 *    so 23.976 Hz wins over 24.0 Hz when both exist, while 24.0 Hz is chosen if 23.976 Hz is absent).
 * 2. Clean integer multiple (2x, 3x, 4x; e.g. 23.976 -> 47.952/48/72, 25 -> 50, 29.97 -> 59.94/60,
 *    30 -> 60), avoiding 3:2 pulldown judder at 60 Hz whenever a closer exact/multiple rate exists.
 * Returns null if [videoFps] is invalid or no matching mode exists at the active resolution.
 */
internal fun selectBestDisplayMode(
    videoFps: Float,
    activeMode: DisplayModeCandidate,
    supportedModes: List<DisplayModeCandidate>,
): DisplayModeCandidate? {
    if (!videoFps.isFinite() || videoFps < 10f || videoFps > 120f) return null
    val sameResolution = supportedModes.filter { mode ->
        mode.physicalWidth == activeMode.physicalWidth &&
            mode.physicalHeight == activeMode.physicalHeight &&
            mode.refreshRateHz.isFinite() &&
            mode.refreshRateHz > 0f
    }
    if (sameResolution.isEmpty()) return null

    // 1. Exact match (handles 23.976 vs 24.0, 29.97 vs 30.0, 59.94 vs 60.0 cleanly).
    val exactTolerance = max(0.05f, videoFps * 0.0012f)
    val exactMatch = sameResolution
        .filter { abs(it.refreshRateHz - videoFps) <= exactTolerance }
        .minByOrNull { abs(it.refreshRateHz - videoFps) }
    if (exactMatch != null) return exactMatch

    // 2. Integer multiple (2x, 3x, 4x).
    data class MultipleCandidate(
        val mode: DisplayModeCandidate,
        val normalizedError: Float,
        val multiplier: Int,
    )
    val multipleMatches = buildList {
        for (k in 2..4) {
            val targetHz = videoFps * k
            val tolerance = max(0.05f * k, targetHz * 0.0015f)
            for (mode in sameResolution) {
                val diff = abs(mode.refreshRateHz - targetHz)
                if (diff <= tolerance) {
                    add(MultipleCandidate(mode, diff / targetHz, k))
                }
            }
        }
    }
    return multipleMatches
        .minWithOrNull(compareBy<MultipleCandidate> { it.normalizedError }.thenBy { it.multiplier })
        ?.mode
}

private val AMLOGIC_HARDWARE_IDENTIFIERS = listOf(
    "amlogic",
    "meson",
    "p281",
    "gxl",
    "s905",
    "tanix",
    "tx3",
)

internal fun isAmlogicHardwareIdentifier(
    hardware: String,
    board: String,
    manufacturer: String,
    brand: String,
    model: String,
    device: String,
    product: String,
): Boolean {
    val combined = "$hardware $board $manufacturer $brand $model $device $product".lowercase()
    return AMLOGIC_HARDWARE_IDENTIFIERS.any { combined.contains(it) }
}

internal fun defaultHdmiPassthroughEnabledFor(
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = sdkInt > ANDROID_API_P && !isAmlogic

internal fun defaultExoNativeMemoryEnabledFor(
    sdkInt: Int,
    isLowRam: Boolean,
): Boolean = sdkInt >= ANDROID_API_O && isLowRam

/**
 * Keep libmpv zero-copy hardware `mediacodec` Surface rendering by default on all devices;
 * forcing `vf=format=yuv420p` drops to CPU `mediacodec-copy` + `swscale` and causes continuous
 * frame stutter on 1080p/4K content on Cortex-A53 / Mali-450 boxes. Users can still enable the
 * setting toggle manually if a specific driver has swapped UV planes.
 */
internal fun defaultAndroidLibmpvYuv420pEnabledFor(
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = false

internal fun isLegacyPcmAudioDeviceFor(
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = sdkInt <= ANDROID_API_P || isAmlogic

internal fun defaultDownmixEnabledFor(
    sdkInt: Int,
    isAmlogic: Boolean,
    hdmiPassthroughEnabled: Boolean,
): Boolean = !hdmiPassthroughEnabled && isLegacyPcmAudioDeviceFor(sdkInt = sdkInt, isAmlogic = isAmlogic)

internal fun isFfmpegAudioDecoderActiveFor(
    decoderPriority: Int,
    hdmiPassthroughEnabled: Boolean,
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = decoderPriority == 2 ||
    (!hdmiPassthroughEnabled && isLegacyPcmAudioDeviceFor(sdkInt = sdkInt, isAmlogic = isAmlogic))

internal fun shouldApplyLegacyGlesColorOptionsFor(
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = sdkInt <= ANDROID_API_P || isAmlogic

internal fun resolveEffectiveLibassRenderModeFor(
    requestedMode: String,
    tunnelingEnabled: Boolean,
    sdkInt: Int,
    glEsVersion: Int,
): String = if (tunnelingEnabled || sdkInt <= ANDROID_API_P || glEsVersion < 0x30000) {
    "OVERLAY"
} else {
    requestedMode
}

internal fun shouldFallbackDolbyVisionToHevc(
    mapDvToHevc: Boolean,
    isDolbyVisionMime: Boolean,
    hasAnyDvDecoder: Boolean,
    hasHardwareDvDecoder: Boolean,
): Boolean = mapDvToHevc && isDolbyVisionMime && (!hasAnyDvDecoder || !hasHardwareDvDecoder)

internal fun isGainAudioProcessorActive(
    superActive: Boolean,
    gainDb: Int,
): Boolean = superActive && abs(gainDb.toFloat()) >= 0.01f
