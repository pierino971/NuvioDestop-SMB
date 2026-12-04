package com.nuvio.app.features.cast

import com.nuvio.app.core.network.createApiHttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Callback bridge registered from `NuvioCastBridge.swift` for iOS Bonjour (`_googlecast._tcp`)
 * discovery and TLS framing using Network.framework (`NWBrowser` / `NWConnection`).
 */
@OptIn(ExperimentalEncodingApi::class)
object NuvioIosCastBridge {
    internal var startDiscoveryImpl: (onDevices: (List<CastDevice>) -> Unit) -> (() -> Unit) = { _ -> {} }
    internal var openTlsImpl: (
        host: String,
        port: Int,
        timeoutMs: Int,
        onConnected: (IosCastTransportCallbacks) -> Unit,
        onError: (String) -> Unit,
    ) -> Unit = { _, _, _, _, onError ->
        onError("iOS native Cast TLS bridge is not registered")
    }

    fun register(
        startDiscovery: (onDeviceFound: (id: String, name: String, host: String, port: Int, model: String?) -> Unit) -> (() -> Unit),
        openTls: (
            host: String,
            port: Int,
            timeoutMs: Int,
            onConnected: (
                sendFrameBase64: (String) -> Unit,
                close: () -> Unit,
                setFrameListener: (onFrameBase64: (String) -> Unit, onClosed: (String?) -> Unit) -> Unit,
            ) -> Unit,
            onError: (String) -> Unit,
        ) -> Unit,
    ) {
        startDiscoveryImpl = { onDevices ->
            val discovered = linkedMapOf<String, CastDevice>()
            startDiscovery { id, name, host, port, model ->
                discovered[id] = CastDevice(
                    id = id,
                    name = name,
                    host = host,
                    port = port,
                    protocol = CastProtocol.Chromecast,
                    modelName = model,
                )
                onDevices(discovered.values.toList())
            }
        }
        openTlsImpl = { host, port, timeoutMs, onConnected, onError ->
            openTls(
                host,
                port,
                timeoutMs,
                { sendFrameBase64, close, setFrameListener ->
                    onConnected(
                        IosCastTransportCallbacks(
                            sendFrame = { bytes -> sendFrameBase64(Base64.encode(bytes)) },
                            closeFn = close,
                            setFrameListener = { onFrame, onClosed ->
                                setFrameListener(
                                    { b64 -> onFrame(Base64.decode(b64)) },
                                    onClosed,
                                )
                            },
                        ),
                    )
                },
                onError,
            )
        }
    }
}

internal class IosCastTransportCallbacks(
    val sendFrame: (ByteArray) -> Unit,
    val closeFn: () -> Unit,
    val setFrameListener: (onFrame: (ByteArray) -> Unit, onClosed: (String?) -> Unit) -> Unit,
)

private class IosCastTlsConnection(
    private val callbacks: IosCastTransportCallbacks,
) : CastTlsConnection {
    private val incomingFrames = Channel<Result<ByteArray>>(Channel.UNLIMITED)

    init {
        callbacks.setFrameListener(
            { frame -> incomingFrames.trySend(Result.success(frame)) },
            { reason ->
                incomingFrames.trySend(Result.failure(Exception(reason ?: "Cast connection closed")))
                incomingFrames.close()
            },
        )
    }

    override suspend fun writeFrame(bytes: ByteArray) {
        callbacks.sendFrame(bytes)
    }

    override suspend fun readFrame(): ByteArray {
        return incomingFrames.receive().getOrThrow()
    }

    override fun close() {
        callbacks.closeFn()
        incomingFrames.close()
    }
}

actual fun isCastingUiAvailable(): Boolean = true

internal actual suspend fun openCastTlsConnection(
    host: String,
    port: Int,
    timeoutMs: Int,
): CastTlsConnection {
    val deferred = CompletableDeferred<CastTlsConnection>()
    NuvioIosCastBridge.openTlsImpl(
        host,
        port,
        timeoutMs,
        { cb -> deferred.complete(IosCastTlsConnection(cb)) },
        { err -> deferred.completeExceptionally(Exception(err)) },
    )
    return deferred.await()
}

internal actual fun startCastDiscovery(
    onDevicesChanged: (List<CastDevice>) -> Unit,
): CastDiscoveryHandle {
    val stopFn = NuvioIosCastBridge.startDiscoveryImpl(onDevicesChanged)
    return object : CastDiscoveryHandle {
        override fun stop() = stopFn()
    }
}

internal actual suspend fun resolveManualDlnaDevice(hostOrUrl: String): CastDevice? {
    val raw = hostOrUrl.trim()
    if (raw.isBlank()) return null
    val client = createApiHttpClient()
    val candidates = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
        listOf(raw)
    } else {
        val host = raw.substringBefore(':')
        val port = raw.substringAfter(':', "").toIntOrNull()
        if (port != null) {
            listOf("http://$host:$port/description.xml", "http://$host:$port/rootDesc.xml")
        } else {
            listOf("http://$host:49152/description.xml", "http://$host:8200/rootDesc.xml", "http://$host:1400/xml/device_description.xml")
        }
    }
    for (url in candidates) {
        val device = runCatching {
            val resp = client.get(url)
            if (!resp.status.isSuccess()) return@runCatching null
            val xml = resp.bodyAsText()
            val parsed = DlnaXml.parseDeviceDescription(xml, url) ?: return@runCatching null
            val u = Url(url)
            CastDevice(
                id = "dlna:${parsed.avTransportControlUrl}",
                name = parsed.friendlyName,
                host = u.host,
                port = if (u.port > 0) u.port else 80,
                protocol = CastProtocol.Dlna,
                modelName = parsed.modelName,
                controlUrl = parsed.avTransportControlUrl,
                renderingControlUrl = parsed.renderingControlUrl,
                serviceType = parsed.serviceType,
            )
        }.getOrNull()
        if (device != null) return device
    }
    return null
}

internal actual fun createCastMediaRelay(): CastMediaRelay? = null

internal actual fun onCastSessionStateChanged(
    active: Boolean,
    title: String?,
    deviceName: String?,
) = Unit
