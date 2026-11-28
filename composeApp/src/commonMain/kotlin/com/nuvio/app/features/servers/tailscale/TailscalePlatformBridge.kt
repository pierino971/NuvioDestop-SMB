package com.nuvio.app.features.servers.tailscale

internal expect object TailscalePlatformBridge {
    val isSupported: Boolean

    suspend fun ensureStarted(): TailscaleBridgeEndpoint

    fun shutdown()

    fun defaultHostname(): String
}

internal expect object TailscaleStorage {
    fun readAutoConnect(): Boolean

    fun writeAutoConnect(enabled: Boolean)
}
