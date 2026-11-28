package com.nuvio.app.features.servers.smb

import android.content.Context
import android.net.wifi.WifiManager
import kotlin.concurrent.Volatile

internal actual object SmbPlatformBackend {
    @Volatile
    private var appContext: Context? = null

    private val androidTransportLazy = lazy { JvmSmbTransport() }
    private val androidDiscoveryLazy = lazy {
        JvmSmbNetworkDiscovery(acquireMulticastLock = ::acquireMulticastLock)
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    actual val isSupported: Boolean = true

    actual val transport: SmbTransport
        get() = androidTransportLazy.value

    actual val discovery: SmbNetworkDiscovery
        get() = androidDiscoveryLazy.value

    actual fun shutdown() {
        if (androidTransportLazy.isInitialized()) {
            androidTransportLazy.value.shutdown()
        }
    }

    private fun acquireMulticastLock(): () -> Unit {
        val lock = runCatching {
            val wifiManager = appContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.createMulticastLock("nuvio-smb-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull() ?: return {}
        return {
            runCatching {
                if (lock.isHeld) lock.release()
            }
        }
    }
}
