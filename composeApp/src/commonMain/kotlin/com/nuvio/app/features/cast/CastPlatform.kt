package com.nuvio.app.features.cast

/** Whether Cast & DLNA controls should be visible on the current device (hidden on Android TV). */
expect fun isCastingUiAvailable(): Boolean

/** Platform-specific framed TLS connection for CastV2 (port 8009). */
interface CastTlsConnection {
    suspend fun writeFrame(bytes: ByteArray)
    suspend fun readFrame(): ByteArray
    fun close()
}

/** Handle to stop active mDNS + SSDP device discovery. */
interface CastDiscoveryHandle {
    fun stop()
}

/**
 * Ephemeral, session-scoped LAN HTTP relay for streams that receivers cannot fetch directly
 * (`file://`, loopback, Tailscale, custom HTTP headers, HLS with headers, converted WebVTT subs).
 */
interface CastMediaRelay {
    /** Starts listening on a LAN interface reachable by [targetDeviceHost]. */
    fun start(targetDeviceHost: String)

    /** Registers the primary media stream and returns its LAN relay URL. */
    fun registerPrimaryMedia(
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        contentType: String? = null,
    ): String

    /** Registers a subtitle track (converting SRT/ASS/TTML to WebVTT on demand) and returns its LAN URL. */
    fun registerSubtitle(
        subtitleId: String,
        sourceUrl: String,
        sourceHeaders: Map<String, String> = emptyMap(),
    ): String

    fun stop()
}

internal expect suspend fun openCastTlsConnection(
    host: String,
    port: Int,
    timeoutMs: Int = 8_000,
): CastTlsConnection

internal expect fun startCastDiscovery(
    onDevicesChanged: (List<CastDevice>) -> Unit,
): CastDiscoveryHandle

internal expect suspend fun resolveManualDlnaDevice(hostOrUrl: String): CastDevice?

internal expect fun createCastMediaRelay(): CastMediaRelay?

internal expect fun onCastSessionStateChanged(
    active: Boolean,
    title: String?,
    deviceName: String?,
)
