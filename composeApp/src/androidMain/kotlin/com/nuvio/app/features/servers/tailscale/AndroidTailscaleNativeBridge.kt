package com.nuvio.app.features.servers.tailscale

internal object AndroidTailscaleNativeBridge {
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("nuvio_tsbridge")
        true
    }.getOrDefault(false)

    external fun nativeStart(stateDir: String): String

    external fun nativeStop()
}
