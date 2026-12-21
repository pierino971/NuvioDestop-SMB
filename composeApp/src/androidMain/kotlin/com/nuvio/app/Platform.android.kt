package com.nuvio.app

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build

class AndroidPlatform : Platform {
    override val name: String = "Android ${Build.VERSION.SDK_INT}"
}

actual fun getPlatform(): Platform = AndroidPlatform()

internal actual val isIos: Boolean = false
internal actual val isDesktop: Boolean = false
internal actual val isWindows: Boolean = false

internal actual val supportsPosterNavigationMotion: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
internal actual val supportsBackdropBlur: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

internal object AndroidPlatformCapabilities {
    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var lowRamCached: Boolean = false

    @Volatile
    private var tvCached: Boolean = false

    fun initialize(context: Context) {
        val appCtx = context.applicationContext ?: context
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val totalRamBytes = runCatching {
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        }.getOrDefault(0L)
        val maxHeap = Runtime.getRuntime().maxMemory()
        val uiMode = appCtx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            runCatching {
                appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            }.getOrDefault(false)
        tvCached = isTv
        lowRamCached = (am?.isLowRamDevice == true) ||
            (totalRamBytes in 1L..2_500_000_000L) ||
            (maxHeap in 1L..256L * 1024L * 1024L)
        initialized = true
    }

    val isTv: Boolean
        get() = tvCached

    val isLowRam: Boolean
        get() = if (initialized) {
            lowRamCached
        } else {
            val maxHeap = Runtime.getRuntime().maxMemory()
            maxHeap in 1L..256L * 1024L * 1024L
        }

    val isLowRamOrTv: Boolean
        get() = isLowRam || tvCached
}

internal actual val isLowRamDevice: Boolean
    get() = AndroidPlatformCapabilities.isLowRam

internal actual val isAndroidTv: Boolean
    get() = AndroidPlatformCapabilities.isTv
