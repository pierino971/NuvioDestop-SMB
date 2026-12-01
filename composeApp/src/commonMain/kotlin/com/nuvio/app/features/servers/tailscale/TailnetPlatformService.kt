package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.servers.ServerProvider

internal expect object TailnetPlatformService {
    fun extraProviders(): List<ServerProvider>

    fun onTailscaleConnected(
        uiState: TailscaleUiState,
        bridgeClient: TailscaleBridgeClient?,
        socksEndpoint: Pair<Int, String>?,
    )

    fun onTailscaleDisconnected()

    fun onLocalSmbChanged()

    fun onProfileLoaded()

    fun onServerConnectionStateChanged(connectionId: String)

    fun refreshPeers()
}
