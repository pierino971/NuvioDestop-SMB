package com.nuvio.app.features.servers.smb

internal actual object SmbPlatformBackend {
    private val androidTransportLazy = lazy { JvmSmbTransport() }

    actual val isSupported: Boolean = true

    actual val transport: SmbTransport
        get() = androidTransportLazy.value

    actual fun shutdown() {
        if (androidTransportLazy.isInitialized()) {
            androidTransportLazy.value.shutdown()
        }
    }
}
