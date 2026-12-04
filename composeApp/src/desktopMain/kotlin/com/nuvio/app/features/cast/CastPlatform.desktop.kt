package com.nuvio.app.features.cast

actual fun isCastingUiAvailable(): Boolean = true

internal actual suspend fun openCastTlsConnection(
    host: String,
    port: Int,
    timeoutMs: Int,
): CastTlsConnection = JvmCastTlsConnection.connect(host, port, timeoutMs)

internal actual fun startCastDiscovery(
    onDevicesChanged: (List<CastDevice>) -> Unit,
): CastDiscoveryHandle = JvmCastDiscovery.startDiscovery(onDevicesChanged = onDevicesChanged)

internal actual suspend fun resolveManualDlnaDevice(hostOrUrl: String): CastDevice? =
    JvmCastDiscovery.resolveManualDlnaDevice(hostOrUrl)

internal actual fun createCastMediaRelay(): CastMediaRelay? = CastMediaHttpServer()

internal actual fun onCastSessionStateChanged(
    active: Boolean,
    title: String?,
    deviceName: String?,
) = Unit
