package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.servers.ServerProvider

internal actual object TailnetPlatformService {
    actual fun extraProviders(): List<ServerProvider> = emptyList()

    actual fun onTailscaleConnected(
        uiState: TailscaleUiState,
        bridgeClient: TailscaleBridgeClient?,
        socksEndpoint: Pair<Int, String>?,
    ) = Unit

    actual fun onTailscaleDisconnected() = Unit

    actual fun onLocalSmbChanged() = Unit

    actual fun onProfileLoaded() = Unit

    actual fun onServerConnectionStateChanged(connectionId: String) = Unit

    actual fun refreshPeers() = Unit
}
