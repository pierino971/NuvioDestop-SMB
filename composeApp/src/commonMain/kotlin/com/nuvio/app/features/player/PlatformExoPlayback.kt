package com.nuvio.app.features.player

internal data class ExoNativeMemoryInfo(
    val ramLabel: String,
    val safeLimitMb: Int,
    val warningLimitMb: Int,
)

internal expect fun applyExoPlayerNativeMemory(enabled: Boolean)

internal expect fun isExoNativeMemorySupported(): Boolean

internal expect fun exoNativeMemoryInfo(): ExoNativeMemoryInfo?

internal expect fun playbackCacheUsableSpaceBytes(): Long

internal expect fun defaultHdmiPassthroughEnabled(): Boolean

internal expect fun defaultAutoFrameRateEnabled(): Boolean

internal expect fun defaultExoNativeMemoryEnabled(): Boolean

internal expect fun defaultMapDV7ToHevc(): Boolean

internal expect fun defaultAndroidLibmpvYuv420pEnabled(): Boolean

internal expect fun defaultDownmixEnabled(): Boolean

internal expect fun isFfmpegAudioDecoderActive(
    decoderPriority: Int,
    hdmiPassthroughEnabled: Boolean,
): Boolean
