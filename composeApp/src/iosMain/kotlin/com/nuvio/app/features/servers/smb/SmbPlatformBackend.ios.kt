package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.tailscale.BridgeSmbTransport
import com.nuvio.app.features.servers.tailscale.TailscalePlatformBridge

internal actual object SmbPlatformBackend {
    private val iosTransportLazy = lazy {
        BridgeSmbTransport(endpointProvider = TailscalePlatformBridge::ensureStarted)
    }

    actual val isSupported: Boolean
        get() = TailscalePlatformBridge.isSupported

    actual val discovery: SmbNetworkDiscovery = EmptySmbNetworkDiscovery

    actual val transport: SmbTransport
        get() = iosTransportLazy.value

    actual fun shutdown() {
        TailscalePlatformBridge.shutdown()
    }
}
