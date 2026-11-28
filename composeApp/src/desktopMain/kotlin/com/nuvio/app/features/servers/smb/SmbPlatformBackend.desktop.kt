package com.nuvio.app.features.servers.smb

internal actual object SmbPlatformBackend {
    private val desktopTransportLazy = lazy { DesktopSmbTransport() }

    actual val isSupported: Boolean = true

    actual val transport: SmbTransport
        get() = desktopTransportLazy.value

    internal val isTransportInitialized: Boolean
        get() = desktopTransportLazy.isInitialized()

    actual fun shutdown() {
        if (desktopTransportLazy.isInitialized()) {
            desktopTransportLazy.value.shutdown()
        }
    }
}
