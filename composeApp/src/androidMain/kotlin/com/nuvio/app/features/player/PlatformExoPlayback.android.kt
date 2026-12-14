package com.nuvio.app.features.player

import android.os.Build
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.nuvio.app.AndroidPlatformCapabilities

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
    model: String = Build.MODEL.orEmpty(),
    device: String = Build.DEVICE.orEmpty(),
    product: String = Build.PRODUCT.orEmpty(),
): Boolean = isAmlogicHardwareIdentifier(
    hardware = hardware,
    board = board,
    manufacturer = manufacturer,
    brand = brand,
    model = model,
    device = device,
    product = product,
)

internal actual fun defaultHdmiPassthroughEnabled(): Boolean =
    defaultHdmiPassthroughEnabledFor(
        sdkInt = Build.VERSION.SDK_INT,
        isAmlogic = isAmlogicDevice(),
    )

internal actual fun defaultAutoFrameRateEnabled(): Boolean =
    AndroidPlatformCapabilities.isTv

internal actual fun defaultExoNativeMemoryEnabled(): Boolean =
    defaultExoNativeMemoryEnabledFor(
        sdkInt = Build.VERSION.SDK_INT,
        isLowRam = AndroidPlatformCapabilities.isLowRam,
    )

@androidx.annotation.OptIn(UnstableApi::class)
private val hasHardwareDolbyVisionDecoderCached: Boolean by lazy {
    runCatching {
        MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false)
            .any { it.hardwareAccelerated }
    }.getOrDefault(false)
}

internal actual fun defaultMapDV7ToHevc(): Boolean =
    !hasHardwareDolbyVisionDecoderCached

internal actual fun defaultAndroidLibmpvYuv420pEnabled(): Boolean =
    defaultAndroidLibmpvYuv420pEnabledFor(
        sdkInt = Build.VERSION.SDK_INT,
        isAmlogic = isAmlogicDevice(),
    )

internal fun isLegacyPcmAudioDevice(
    sdkInt: Int = Build.VERSION.SDK_INT,
    isAmlogic: Boolean = isAmlogicDevice(),
): Boolean = isLegacyPcmAudioDeviceFor(sdkInt = sdkInt, isAmlogic = isAmlogic)

internal actual fun defaultDownmixEnabled(): Boolean =
    defaultDownmixEnabledFor(
        sdkInt = Build.VERSION.SDK_INT,
        isAmlogic = isAmlogicDevice(),
        hdmiPassthroughEnabled = defaultHdmiPassthroughEnabled(),
    )

internal actual fun isFfmpegAudioDecoderActive(
    decoderPriority: Int,
    hdmiPassthroughEnabled: Boolean,
): Boolean = isFfmpegAudioDecoderActiveFor(
    decoderPriority = decoderPriority,
    hdmiPassthroughEnabled = hdmiPassthroughEnabled,
    sdkInt = Build.VERSION.SDK_INT,
    isAmlogic = isAmlogicDevice(),
)
