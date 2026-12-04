package com.nuvio.app.features.cast

import android.content.Context
import android.net.wifi.WifiManager
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.ui.AndroidTvNavigationBridge

private var castAppContext: Context? = null

internal fun initAndroidCastPlatform(context: Context) {
    castAppContext = context.applicationContext
}

actual fun isCastingUiAvailable(): Boolean {
    val ctx = castAppContext ?: return true
    return !AndroidTvNavigationBridge.isAndroidTvDevice(ctx)
}

internal actual suspend fun openCastTlsConnection(
    host: String,
    port: Int,
    timeoutMs: Int,
): CastTlsConnection = JvmCastTlsConnection.connect(host, port, timeoutMs)

internal actual fun startCastDiscovery(
    onDevicesChanged: (List<CastDevice>) -> Unit,
): CastDiscoveryHandle {
    val lock = runCatching {
        val wifi = castAppContext?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifi?.createMulticastLock("nuvio-cast-discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    return JvmCastDiscovery.startDiscovery(
        onDevicesChanged = onDevicesChanged,
        onStopExtra = {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        },
    )
}

internal actual suspend fun resolveManualDlnaDevice(hostOrUrl: String): CastDevice? =
    JvmCastDiscovery.resolveManualDlnaDevice(hostOrUrl)

internal actual fun createCastMediaRelay(): CastMediaRelay? = CastMediaHttpServer()

internal actual fun onCastSessionStateChanged(
    active: Boolean,
    title: String?,
    deviceName: String?,
) {
    // PlayerNowPlayingService only runs on full flavor when enabled; kept safe here without leaking full-only deps.
    if (!AppFeaturePolicy.mediaPlaybackForegroundServiceEnabled) return
}
