package com.nuvio.app.features.servers.tailscale

internal actual object TailscalePlatformBridge {
    actual val isSupported: Boolean = false

    actual suspend fun ensureStarted(): TailscaleBridgeEndpoint =
        error("Built-in Tailscale is not bundled in this iOS build.")

    actual fun shutdown() = Unit

    actual fun defaultHostname(): String = "nuvio-ios"
}
