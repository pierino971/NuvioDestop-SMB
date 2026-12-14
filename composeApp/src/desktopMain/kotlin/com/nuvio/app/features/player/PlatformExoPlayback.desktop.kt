package com.nuvio.app.features.player

internal actual fun applyExoPlayerNativeMemory(enabled: Boolean) = Unit

internal actual fun isExoNativeMemorySupported(): Boolean = false

internal actual fun exoNativeMemoryInfo(): ExoNativeMemoryInfo? = null

internal actual fun playbackHeapBufferMaxMb(): Int = PlaybackBufferSettings.MIN_TARGET_MB

internal actual fun playbackCacheUsableSpaceBytes(): Long = 0L

internal actual fun defaultHdmiPassthroughEnabled(): Boolean = false

internal actual fun defaultAutoFrameRateEnabled(): Boolean = false

internal actual fun defaultExoNativeMemoryEnabled(): Boolean = false

internal actual fun defaultMapDV7ToHevc(): Boolean = false

internal actual fun defaultAndroidLibmpvYuv420pEnabled(): Boolean = false

internal actual fun defaultDownmixEnabled(): Boolean = false

internal actual fun isFfmpegAudioDecoderActive(
    decoderPriority: Int,
    hdmiPassthroughEnabled: Boolean,
): Boolean = decoderPriority == 2
