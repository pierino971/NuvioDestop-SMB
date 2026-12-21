package com.nuvio.app.features.player

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.NuvioEngineConfig
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator

@UnstableApi
internal object NuvioExoPlayerPerformanceHelper {
    const val ALLOCATOR_SEGMENT_SIZE = 64 * 1024
    const val NATIVE_ARENA_CHUNK_SIZE = 64 * 1024
    private const val MIN_BUFFER_MB = 25
    private const val MIN_BUFFER_MS = 15_000
    private const val MAX_BUFFER_MS = 45_000
    private const val BUFFER_FOR_PLAYBACK_MS = 3_000
    private const val LOCAL_FILE_MIN_BUFFER_MS = 5_000
    private const val LOCAL_FILE_MAX_BUFFER_MS = 15_000
    private const val LOCAL_FILE_TARGET_BUFFER_MB = 48
    private const val LOOPBACK_MIN_BUFFER_MS = 10_000
    private const val LOOPBACK_MAX_BUFFER_MS = 25_000
    private const val LOOPBACK_BUFFER_FOR_PLAYBACK_MS = 1_500
    private const val LOOPBACK_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500
    private const val LOOPBACK_TARGET_BUFFER_MB = 32
    private const val LOOPBACK_HEAP_TARGET_BUFFER_MB = 24
    private const val LOW_RAM_MIN_BUFFER_MS = 10_000
    private const val LOW_RAM_MAX_BUFFER_MS = 25_000
    private const val LOW_RAM_TARGET_BUFFER_MB = 32
    private const val LOW_RAM_THRESHOLD_BYTES = (2.3 * 1024 * 1024 * 1024).toLong()
    private const val BACK_BUFFER_TARGET_SHARE_NUM = 1L
    private const val BACK_BUFFER_TARGET_SHARE_DEN = 2L

    internal data class StockLoadControlProfile(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val backBufferMs: Int,
        val retainBackBufferFromKeyframe: Boolean,
        val targetBufferBytes: Int,
        val prioritizeTimeOverSizeThresholds: Boolean,
    )

    @Volatile
    var enabled: Boolean = false
        set(value) {
            val active = value && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            field = active
            if (active) {
                NuvioEngineConfig.set(NuvioEngineConfig.nuvioMode())
            } else {
                NuvioEngineConfig.set(NuvioEngineConfig.stockMode())
            }
        }

    fun getWarningNativeMemoryLimitMb(context: Context): Int {
        val totalMem = deviceRamBytes(context)
        val gb = 1024L * 1024L * 1024L
        return when {
            totalMem <= 0L -> 260
            totalMem < 1.15 * gb -> 130
            totalMem < 1.45 * gb -> 260
            totalMem < 2.3 * gb -> 260
            totalMem < 3.2 * gb -> 650
            totalMem < 4.8 * gb -> 1200
            totalMem < 6.8 * gb -> 2000
            else -> 2000
        }
    }

    fun getSafeNativeMemoryLimitMb(context: Context): Int =
        safeNativeMemoryLimitMbForRam(deviceRamBytes(context))

    internal fun safeNativeMemoryLimitMbForRam(totalMem: Long): Int {
        val gb = 1024L * 1024L * 1024L
        return when {
            totalMem <= 0L -> 200
            totalMem < 1.15 * gb -> 64
            totalMem < 1.45 * gb -> 64
            totalMem < 2.3 * gb -> 64
            totalMem < 3.2 * gb -> 500
            totalMem < 4.8 * gb -> 1000
            totalMem < 6.8 * gb -> 1600
            else -> 2000
        }
    }

    internal fun isLowRam(totalRamBytes: Long, isAndroidLowRam: Boolean): Boolean =
        isAndroidLowRam || (totalRamBytes > 0L && totalRamBytes < LOW_RAM_THRESHOLD_BYTES)

    fun isLowRamDevice(context: Context): Boolean {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isAndroidLowRam = activityManager?.isLowRamDevice == true
        return isLowRam(deviceRamBytes(context), isAndroidLowRam)
    }

    internal fun resolveStockLoadControlProfile(
        loopbackSource: Boolean,
        localFileSource: Boolean,
        lowRamDevice: Boolean,
        nativeMemoryEnabled: Boolean = enabled,
    ): StockLoadControlProfile = when {
        loopbackSource -> StockLoadControlProfile(
            minBufferMs = LOOPBACK_MIN_BUFFER_MS,
            maxBufferMs = LOOPBACK_MAX_BUFFER_MS,
            bufferForPlaybackMs = LOOPBACK_BUFFER_FOR_PLAYBACK_MS,
            bufferForPlaybackAfterRebufferMs = LOOPBACK_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            backBufferMs = 0,
            retainBackBufferFromKeyframe = false,
            targetBufferBytes = (if (nativeMemoryEnabled) LOOPBACK_TARGET_BUFFER_MB else LOOPBACK_HEAP_TARGET_BUFFER_MB) * 1024 * 1024,
            prioritizeTimeOverSizeThresholds = false,
        )
        localFileSource -> StockLoadControlProfile(
            minBufferMs = LOCAL_FILE_MIN_BUFFER_MS,
            maxBufferMs = LOCAL_FILE_MAX_BUFFER_MS,
            bufferForPlaybackMs = BUFFER_FOR_PLAYBACK_MS,
            bufferForPlaybackAfterRebufferMs = BUFFER_FOR_PLAYBACK_MS,
            backBufferMs = 0,
            retainBackBufferFromKeyframe = false,
            targetBufferBytes = (if (lowRamDevice) LOW_RAM_TARGET_BUFFER_MB else LOCAL_FILE_TARGET_BUFFER_MB) * 1024 * 1024,
            prioritizeTimeOverSizeThresholds = false,
        )
        lowRamDevice -> StockLoadControlProfile(
            minBufferMs = LOW_RAM_MIN_BUFFER_MS,
            maxBufferMs = LOW_RAM_MAX_BUFFER_MS,
            bufferForPlaybackMs = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
            bufferForPlaybackAfterRebufferMs = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            backBufferMs = 0,
            retainBackBufferFromKeyframe = false,
            targetBufferBytes = LOW_RAM_TARGET_BUFFER_MB * 1024 * 1024,
            prioritizeTimeOverSizeThresholds = false,
        )
        else -> StockLoadControlProfile(
            minBufferMs = DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
            maxBufferMs = 50_000,
            bufferForPlaybackMs = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
            bufferForPlaybackAfterRebufferMs = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            backBufferMs = PlaybackBufferSettings.DEFAULT_BACK_BUFFER_MS,
            retainBackBufferFromKeyframe = true,
            targetBufferBytes = C.LENGTH_UNSET,
            prioritizeTimeOverSizeThresholds = DefaultLoadControl.DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
        )
    }

    fun getFriendlyRamLabel(context: Context): String {
        val totalMem = deviceRamBytes(context)
        val gb = 1024L * 1024L * 1024L
        return when {
            totalMem <= 0L -> "Unknown"
            totalMem < 1.15 * gb -> "1 GB"
            totalMem < 1.45 * gb -> "1.5 GB"
            totalMem < 2.3 * gb -> "2 GB"
            totalMem < 3.2 * gb -> "3 GB"
            totalMem < 4.8 * gb -> "4 GB"
            totalMem < 6.8 * gb -> "6 GB"
            totalMem < 9.6 * gb -> "8 GB"
            totalMem < 13.8 * gb -> "12 GB"
            else -> "16 GB"
        }
    }

    fun buildLoadControl(
        context: Context,
        bufferSettings: PlaybackBufferSettings = PlaybackBufferSettings(),
        localFileSource: Boolean = false,
        loopbackSource: Boolean = false,
    ): DefaultLoadControl {
        val lowRamDevice = isLowRamDevice(context)
        if ((localFileSource || loopbackSource) && !bufferSettings.enabled) {
            return localOrLoopbackLoadControl(
                loopbackSource = loopbackSource,
                localFileSource = localFileSource,
                lowRamDevice = lowRamDevice,
            )
        }
        if (bufferSettings.enabled) {
            return buildCustomLoadControl(context, bufferSettings)
        }
        if (!enabled) {
            val profile = resolveStockLoadControlProfile(
                loopbackSource = false,
                localFileSource = false,
                lowRamDevice = lowRamDevice,
            )
            if (lowRamDevice) {
                Log.i(
                    TAG,
                    "low-RAM stock load control targetMb=${profile.targetBufferBytes / (1024 * 1024)} " +
                        "minMs=${profile.minBufferMs} maxMs=${profile.maxBufferMs}",
                )
            }
            return DefaultLoadControl.Builder()
                .setTargetBufferBytes(profile.targetBufferBytes)
                .setBackBuffer(profile.backBufferMs, profile.retainBackBufferFromKeyframe)
                .setBufferDurationsMs(
                    profile.minBufferMs,
                    profile.maxBufferMs,
                    profile.bufferForPlaybackMs,
                    profile.bufferForPlaybackAfterRebufferMs,
                )
                .setPrioritizeTimeOverSizeThresholds(profile.prioritizeTimeOverSizeThresholds)
                .build()
        }

        val targetBufferMb = getSafeNativeMemoryLimitMb(context).coerceAtLeast(MIN_BUFFER_MB)
        return nativeLoadControl(
            targetBufferMb = targetBufferMb,
            minBufferMs = if (lowRamDevice) LOW_RAM_MIN_BUFFER_MS else MIN_BUFFER_MS,
            maxBufferMs = if (lowRamDevice) LOW_RAM_MAX_BUFFER_MS else MAX_BUFFER_MS,
            bufferForPlaybackMs = BUFFER_FOR_PLAYBACK_MS,
            bufferForPlaybackAfterRebufferMs = BUFFER_FOR_PLAYBACK_MS,
            backBufferMs = if (lowRamDevice) 0 else PlaybackBufferSettings.DEFAULT_BACK_BUFFER_MS,
        )
    }

    /**
     * Downloaded files and loopback LAN/SMB proxy streams do not need a large buffer: keep the
     * buffer compact and let the byte cap win over the time thresholds.
     */
    private fun localOrLoopbackLoadControl(
        loopbackSource: Boolean,
        localFileSource: Boolean,
        lowRamDevice: Boolean,
    ): DefaultLoadControl {
        val profile = resolveStockLoadControlProfile(
            loopbackSource = loopbackSource,
            localFileSource = localFileSource,
            lowRamDevice = lowRamDevice,
            nativeMemoryEnabled = enabled,
        )
        val rawTargetMb = profile.targetBufferBytes / (1024 * 1024)
        if (enabled) {
            return nativeLoadControl(
                targetBufferMb = rawTargetMb.coerceAtLeast(MIN_BUFFER_MB),
                minBufferMs = profile.minBufferMs,
                maxBufferMs = profile.maxBufferMs,
                bufferForPlaybackMs = profile.bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs = profile.bufferForPlaybackAfterRebufferMs,
                backBufferMs = profile.backBufferMs,
            )
        }
        Log.i(
            TAG,
            "${if (loopbackSource) "loopback" else "local file"} load control targetMb=$rawTargetMb " +
                "minMs=${profile.minBufferMs} maxMs=${profile.maxBufferMs}",
        )
        return DefaultLoadControl.Builder()
            .setTargetBufferBytes(profile.targetBufferBytes)
            .setBufferDurationsMs(
                profile.minBufferMs,
                profile.maxBufferMs,
                profile.bufferForPlaybackMs,
                profile.bufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholds(profile.prioritizeTimeOverSizeThresholds)
            .setBackBuffer(profile.backBufferMs, profile.retainBackBufferFromKeyframe)
            .build()
    }

    private fun buildCustomLoadControl(
        context: Context,
        bufferSettings: PlaybackBufferSettings,
    ): DefaultLoadControl {
        val maxTargetMb = if (enabled) {
            getWarningNativeMemoryLimitMb(context)
        } else {
            playbackHeapBufferMaxMb()
        }
        val settings = bufferSettings.sanitized(enabled, maxTargetMb)
        if (enabled) {
            return nativeLoadControl(
                targetBufferMb = settings.targetBufferSizeMb,
                minBufferMs = settings.minBufferMs,
                maxBufferMs = settings.maxBufferMs,
                bufferForPlaybackMs = settings.bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs = settings.bufferForPlaybackAfterRebufferMs,
                backBufferMs = effectiveBackBufferMs(settings.backBufferDurationMs, settings.minBufferMs),
            )
        }
        val targetBytes = (settings.targetBufferSizeMb.toLong() * 1024L * 1024L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        Log.i(TAG, "heap load control targetMb=${settings.targetBufferSizeMb}")
        return DefaultLoadControl.Builder()
            .setTargetBufferBytes(targetBytes)
            .setBufferDurationsMs(
                settings.minBufferMs,
                settings.maxBufferMs,
                settings.bufferForPlaybackMs,
                settings.bufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(settings.backBufferDurationMs, retainBackBufferFromKeyframe(settings.backBufferDurationMs))
            .build()
    }

    private fun nativeLoadControl(
        targetBufferMb: Int,
        minBufferMs: Int,
        maxBufferMs: Int,
        bufferForPlaybackMs: Int,
        bufferForPlaybackAfterRebufferMs: Int,
        backBufferMs: Int,
    ): DefaultLoadControl {
        val targetBufferBytes = (targetBufferMb.toLong() * 1024L * 1024L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        if (ALLOCATOR_SEGMENT_SIZE != NATIVE_ARENA_CHUNK_SIZE) {
            Log.w(
                TAG,
                "Allocator segment $ALLOCATOR_SEGMENT_SIZE does not match the native arena chunk " +
                    "$NATIVE_ARENA_CHUNK_SIZE; native pooling is disabled",
            )
        }
        Log.i(TAG, "native load control targetMb=$targetBufferMb backBufferMs=$backBufferMs")
        // Keep initialAllocationCount = 0 for forceNativeAllocation: DefaultAllocator.trim()
        // explicitly skips freeAllocation() on initialAllocations[], which otherwise leaks
        // initialAllocationCount * 64 KB out of DefaultAllocatorNative's static 32 MB arenaPool
        // on every ExoPlayer release() cycle. With 0, allocate() still pops zero-syscall chunks
        // from arenaPool and reset()/trim() returns 100% of them back to arenaPool.
        return DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, ALLOCATOR_SEGMENT_SIZE, 0, true))
            .setTargetBufferBytes(targetBufferBytes)
            .setBufferDurationsMs(
                minBufferMs,
                maxBufferMs,
                bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(backBufferMs, retainBackBufferFromKeyframe(backBufferMs))
            .build()
    }

    internal fun retainBackBufferFromKeyframe(backBufferMs: Int): Boolean = backBufferMs > 0

    private fun effectiveBackBufferMs(backBufferMs: Int, minBufferMs: Int): Int {
        if (backBufferMs <= 0) return 0
        val ceiling = (minBufferMs.toLong() * BACK_BUFFER_TARGET_SHARE_NUM / BACK_BUFFER_TARGET_SHARE_DEN).toInt()
        return backBufferMs.coerceAtMost(ceiling)
    }

    internal fun deviceRamBytes(context: Context): Long {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (activityManager != null) {
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            if (memoryInfo.totalMem > 0L) return memoryInfo.totalMem
        }
        return ramFromMemInfo()
    }

    private fun ramFromMemInfo(): Long {
        return try {
            val firstLine = java.io.File("/proc/meminfo").useLines { it.firstOrNull().orEmpty() }
            val match = Regex("\\d+").find(firstLine) ?: return 0L
            match.value.toLong() * 1024L
        } catch (_: Exception) {
            0L
        }
    }

    private const val TAG = "NuvioExoPerf"
}
