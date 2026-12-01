package com.nuvio.app.features.servers.tailscale

internal object AndroidTailscaleNativeBridge {
    val loadError: String?
    val isAvailable: Boolean

    init {
        var error: String? = null
        val loaded = try {
            System.loadLibrary("nuvio_tsbridge")
            true
        } catch (t: Throwable) {
            error = t.message ?: t::class.simpleName ?: "Unknown JNI load failure"
            false
        }
        loadError = error
        isAvailable = loaded
    }

    external fun nativeStart(stateDir: String): String

    external fun nativeStop()
}
