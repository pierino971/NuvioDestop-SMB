package com.nuvio.app.features.player

import android.os.Build

internal actual fun applyExoPlayerNativeMemory(enabled: Boolean) {
    NuvioExoPlayerPerformanceHelper.enabled = enabled && isExoNativeMemorySupported()
}

internal actual fun isExoNativeMemorySupported(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

internal actual fun exoNativeMemoryInfo(): ExoNativeMemoryInfo? {
    if (!isExoNativeMemorySupported()) return null
    val context = PlayerSettingsStorage.applicationContext() ?: return null
    return ExoNativeMemoryInfo(
        ramLabel = NuvioExoPlayerPerformanceHelper.getFriendlyRamLabel(context),
        safeLimitMb = NuvioExoPlayerPerformanceHelper.getSafeNativeMemoryLimitMb(context),
        warningLimitMb = NuvioExoPlayerPerformanceHelper.getWarningNativeMemoryLimitMb(context),
    )
}

internal actual fun playbackHeapBufferMaxMb(): Int =
    computePlaybackHeapBufferMaxMb(Runtime.getRuntime().maxMemory() / (1024L * 1024L))

internal fun computePlaybackHeapBufferMaxMb(maxHeapMb: Long): Int {
    val lowRam = maxHeapMb < 512L
    val raw = (maxHeapMb * if (lowRam) 0.65 else 0.85).toInt()
    val budget = if (lowRam) {
        raw.coerceAtMost((maxHeapMb - 210L).toInt()).coerceAtLeast(PlaybackBufferSettings.MIN_TARGET_MB)
    } else {
        raw
    }
    return (budget / PlaybackBufferSettings.TARGET_STEP_MB * PlaybackBufferSettings.TARGET_STEP_MB)
        .coerceIn(PlaybackBufferSettings.MIN_TARGET_MB, 4_096)
}

internal actual fun playbackCacheUsableSpaceBytes(): Long {
    val context = PlayerSettingsStorage.applicationContext() ?: return 0L
    return context.cacheDir.usableSpace.coerceAtLeast(0L)
}

internal fun isAmlogicDevice(
    hardware: String = Build.HARDWARE.orEmpty(),
    board: String = Build.BOARD.orEmpty(),
    manufacturer: String = Build.MANUFACTURER.orEmpty(),
    brand: String = Build.BRAND.orEmpty(),
): Boolean {
    val combined = "$hardware $board $manufacturer $brand".lowercase()
    return combined.contains("amlogic") || combined.contains("meson")
}

internal actual fun defaultHdmiPassthroughEnabled(): Boolean =
    defaultHdmiPassthroughEnabledFor(
        sdkInt = Build.VERSION.SDK_INT,
        isAmlogic = isAmlogicDevice(),
    )

internal fun defaultHdmiPassthroughEnabledFor(
    sdkInt: Int,
    isAmlogic: Boolean,
): Boolean = sdkInt > Build.VERSION_CODES.P && !isAmlogic
