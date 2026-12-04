package com.nuvio.app.features.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Pure-Kotlin mDNS (`_googlecast._tcp.local.`) + UPnP SSDP (`AVTransport:1` / `MediaRenderer:1`)
 * discovery plus manual DLNA IP probing shared by Android and Desktop.
 */
internal object JvmCastDiscovery {
    private val MDNS_GROUP: InetAddress = InetAddress.getByName("224.0.0.251")
    private const val MDNS_PORT = 5353
    private val SSDP_GROUP: InetAddress = InetAddress.getByName("239.255.255.250")
    private const val SSDP_PORT = 1900

    private val probeHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun startDiscovery(
        onDevicesChanged: (List<CastDevice>) -> Unit,
        onStopExtra: () -> Unit = {},
    ): CastDiscoveryHandle {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val devices = ConcurrentHashMap<String, CastDevice>()
        val mdnsSockets = mutableListOf<MulticastSocket>()
        val ssdpSockets = mutableListOf<DatagramSocket>()

        fun publishDevice(device: CastDevice) {
            devices[device.id] = device
            onDevicesChanged(
                devices.values.sortedWith(
                    compareBy<CastDevice> { it.protocol.ordinal }.thenBy { it.name.lowercase() },
                ),
            )
        }

        // mDNS listener + active PTR querier for _googlecast._tcp.local.
        val mdnsJob: Job = scope.launch {
            val mdnsSocket = runCatching {
                MulticastSocket(MDNS_PORT).apply {
                    reuseAddress = true
                    soTimeout = 1_500
                    runCatching { joinGroup(MDNS_GROUP) }
                    activeIpv4Interfaces().forEach { nif ->
                        runCatching { joinGroup(InetSocketAddress(MDNS_GROUP, MDNS_PORT), nif) }
                    }
                }
            }.getOrElse {
                runCatching {
                    MulticastSocket().apply {
                        reuseAddress = true
                        soTimeout = 1_500
                    }
                }.getOrNull()
            } ?: return@launch
            mdnsSockets += mdnsSocket

            val queryPacketBytes = buildMdnsPtrQuery("_googlecast._tcp.local.")
            launch {
                repeat(4) {
                    if (!isActive) return@launch
                    runCatching {
                        mdnsSocket.send(DatagramPacket(queryPacketBytes, queryPacketBytes.size, MDNS_GROUP, MDNS_PORT))
                    }
                    delay(2_000L)
                }
            }

            val recvBuf = ByteArray(4096)
            val srvRecords = ConcurrentHashMap<String, SrvInfo>()
            val txtRecords = ConcurrentHashMap<String, Map<String, String>>()
            val aRecords = ConcurrentHashMap<String, String>()

            while (isActive) {
                val packet = DatagramPacket(recvBuf, recvBuf.size)
                val received = runCatching { mdnsSocket.receive(packet); true }.getOrDefault(false)
                if (!received) continue
                parseMdnsPacket(
                    data = packet.data,
                    length = packet.length,
                    sourceIp = packet.address?.hostAddress,
                    srvRecords = srvRecords,
                    txtRecords = txtRecords,
                    aRecords = aRecords,
                    onCastResolved = ::publishDevice,
                )
            }
        }

        // UPnP SSDP M-SEARCH for AVTransport:1 & MediaRenderer:1
        val ssdpJob: Job = scope.launch {
            val socket = runCatching {
                DatagramSocket().apply {
                    reuseAddress = true
                    soTimeout = 1_500
                }
            }.getOrNull() ?: return@launch
            ssdpSockets += socket

            val targets = listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
            )
            launch {
                repeat(3) {
                    if (!isActive) return@launch
                    for (st in targets) {
                        val payload = buildSsdpSearch(st)
                        runCatching {
                            socket.send(DatagramPacket(payload, payload.size, SSDP_GROUP, SSDP_PORT))
                        }
                    }
                    delay(2_500L)
                }
            }

            val fetchedLocations = ConcurrentHashMap.newKeySet<String>()
            val buf = ByteArray(4096)
            while (isActive) {
                val packet = DatagramPacket(buf, buf.size)
                val ok = runCatching { socket.receive(packet); true }.getOrDefault(false)
                if (!ok) continue
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val location = extractHttpHeader(text, "LOCATION") ?: continue
                if (!fetchedLocations.add(location)) continue
                launch {
                    fetchDlnaDescription(location)?.let(::publishDevice)
                }
            }
        }

        return object : CastDiscoveryHandle {
            override fun stop() {
                mdnsJob.cancel()
                ssdpJob.cancel()
                mdnsSockets.forEach { runCatching { it.close() } }
                ssdpSockets.forEach { runCatching { it.close() } }
                scope.cancel()
                onStopExtra()
            }
        }
    }

    suspend fun resolveManualDlnaDevice(hostOrUrl: String): CastDevice? = withContext(Dispatchers.IO) {
        val raw = hostOrUrl.trim()
        if (raw.isBlank()) return@withContext null

        val candidates = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            listOf(raw)
        } else {
            val host = raw.substringBefore(':').trim()
            val explicitPort = raw.substringAfter(':', "").toIntOrNull()
            if (explicitPort != null) {
                listOf(
                    "http://$host:$explicitPort/description.xml",
                    "http://$host:$explicitPort/rootDesc.xml",
                    "http://$host:$explicitPort/DeviceDescription.xml",
                    "http://$host:$explicitPort/dmr/description.xml",
                )
            } else {
                listOf(
                    "http://$host:49152/description.xml",
                    "http://$host:49153/description.xml",
                    "http://$host:1400/xml/device_description.xml",
                    "http://$host:8200/rootDesc.xml",
                    "http://$host:7676/smp_7_",
                    "http://$host:9197/dmr",
                    "http://$host:8080/description.xml",
                    "http://$host:80/description.xml",
                )
            }
        }

        for (candidateUrl in candidates) {
            fetchDlnaDescription(candidateUrl)?.let { return@withContext it }
        }

        // Allow direct AVTransport URL fallback if user supplied IP without running SSDP description endpoint
        val cleanHost = raw.removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':')
        val cleanPort = raw.substringAfterLast(':', "").substringBefore('/').toIntOrNull() ?: 49152
        if (cleanHost.isBlank()) return@withContext null
        CastDevice(
            id = "dlna:$cleanHost:$cleanPort",
            name = "DLNA ($cleanHost)",
            host = cleanHost,
            port = cleanPort,
            protocol = CastProtocol.Dlna,
            controlUrl = "http://$cleanHost:$cleanPort/upnp/control/AVTransport1",
            renderingControlUrl = "http://$cleanHost:$cleanPort/upnp/control/RenderingControl1",
            serviceType = DlnaXml.AV_TRANSPORT_SERVICE,
        )
    }

    internal fun fetchDlnaDescription(locationUrl: String): CastDevice? {
        return runCatching {
            val req = Request.Builder().url(locationUrl).get().build()
            val body = probeHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string().orEmpty()
            }
            val parsed = DlnaXml.parseDeviceDescription(body, locationUrl) ?: return null
            val uri = runCatching { java.net.URI(locationUrl) }.getOrNull()
            val host = uri?.host ?: return null
            val port = uri.port.takeIf { it > 0 } ?: 80
            val id = "dlna:${parsed.avTransportControlUrl}"
            CastDevice(
                id = id,
                name = parsed.friendlyName,
                host = host,
                port = port,
                protocol = CastProtocol.Dlna,
                modelName = parsed.modelName,
                controlUrl = parsed.avTransportControlUrl,
                renderingControlUrl = parsed.renderingControlUrl,
                serviceType = parsed.serviceType,
            )
        }.getOrNull()
    }

    private fun extractHttpHeader(packetText: String, headerName: String): String? {
        for (line in packetText.split('\n')) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            if (name.equals(headerName, ignoreCase = true)) {
                return line.substring(idx + 1).trim().trimEnd('\r')
            }
        }
        return null
    }

    private fun buildSsdpSearch(st: String): ByteArray {
        val msg = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: 239.255.255.250:1900\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: ").append(st).append("\r\n\r\n")
        }
        return msg.toByteArray(Charsets.UTF_8)
    }

    private fun activeIpv4Interfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { nif ->
            nif.isUp && !nif.isLoopback && nif.supportsMulticast() &&
                nif.inetAddresses.toList().any { it is Inet4Address }
        }
    }.getOrDefault(emptyList())

    private fun buildMdnsPtrQuery(serviceName: String): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: ID=0, Flags=0, QDCOUNT=1, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        serviceName.trimEnd('.').split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        // QTYPE = PTR (12), QCLASS = IN (1)
        out.write(byteArrayOf(0, 12, 0, 1))
        return out.toByteArray()
    }

    private data class SrvInfo(val target: String, val port: Int)

    private fun parseMdnsPacket(
        data: ByteArray,
        length: Int,
        sourceIp: String?,
        srvRecords: ConcurrentHashMap<String, SrvInfo>,
        txtRecords: ConcurrentHashMap<String, Map<String, String>>,
        aRecords: ConcurrentHashMap<String, String>,
        onCastResolved: (CastDevice) -> Unit,
    ) {
        if (length < 12) return
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)
        val nsCount = readU16(data, 8)
        val arCount = readU16(data, 10)
        var offset = 12

        repeat(qdCount) {
            val (_, next) = readDnsName(data, length, offset) ?: return
            offset = next + 4
            if (offset > length) return
        }

        val discoveredInstances = mutableSetOf<String>()
        val totalRr = anCount + nsCount + arCount
        repeat(totalRr) {
            val (name, afterName) = readDnsName(data, length, offset) ?: return
            if (afterName + 10 > length) return
            val type = readU16(data, afterName)
            val rdLength = readU16(data, afterName + 8)
            val rdataOffset = afterName + 10
            val nextOffset = rdataOffset + rdLength
            if (nextOffset > length) return

            val normName = name.lowercase()
            when (type) {
                12 -> { // PTR
                    val (target, _) = readDnsName(data, length, rdataOffset) ?: return@repeat
                    if (normName.endsWith("_googlecast._tcp.local")) {
                        discoveredInstances += target.lowercase()
                    }
                }
                33 -> { // SRV
                    if (rdLength >= 6) {
                        val port = readU16(data, rdataOffset + 4)
                        val (target, _) = readDnsName(data, length, rdataOffset + 6) ?: return@repeat
                        srvRecords[normName] = SrvInfo(target.lowercase(), port)
                        if (normName.contains("_googlecast._tcp.local")) {
                            discoveredInstances += normName
                        }
                    }
                }
                16 -> { // TXT
                    val map = parseTxtRecord(data, rdataOffset, rdLength)
                    txtRecords[normName] = map
                    if (normName.contains("_googlecast._tcp.local")) {
                        discoveredInstances += normName
                    }
                }
                1 -> { // A (IPv4)
                    if (rdLength == 4) {
                        val ip = "${data[rdataOffset].toInt() and 0xFF}.${data[rdataOffset + 1].toInt() and 0xFF}." +
                            "${data[rdataOffset + 2].toInt() and 0xFF}.${data[rdataOffset + 3].toInt() and 0xFF}"
                        aRecords[normName] = ip
                    }
                }
            }
            offset = nextOffset
        }

        for (instance in discoveredInstances) {
            val srv = srvRecords[instance] ?: continue
            val host = aRecords[srv.target] ?: sourceIp ?: continue
            val txt = txtRecords[instance].orEmpty()
            val friendlyName = txt["fn"]?.takeIf { it.isNotBlank() }
                ?: instance.substringBefore("._googlecast").replace('-', ' ')
            val deviceId = txt["id"]?.takeIf { it.isNotBlank() } ?: "$host:${srv.port}"
            onCastResolved(
                CastDevice(
                    id = "cast:$deviceId",
                    name = friendlyName,
                    host = host,
                    port = srv.port,
                    protocol = CastProtocol.Chromecast,
                    modelName = txt["md"],
                ),
            )
        }
    }

    private fun parseTxtRecord(data: ByteArray, start: Int, len: Int): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var pos = start
        val end = start + len
        while (pos < end) {
            val itemLen = data[pos++].toInt() and 0xFF
            if (itemLen <= 0 || pos + itemLen > end) break
            val entry = String(data, pos, itemLen, Charsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0) {
                result[entry.substring(0, eq)] = entry.substring(eq + 1)
            }
            pos += itemLen
        }
        return result
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readDnsName(data: ByteArray, limit: Int, startOffset: Int): Pair<String, Int>? {
        val parts = mutableListOf<String>()
        var offset = startOffset
        var jumped = false
        var resumeOffset = startOffset
        var guard = 0
        while (offset < limit && guard++ < 64) {
            val len = data[offset].toInt() and 0xFF
            when {
                len == 0 -> {
                    if (!jumped) resumeOffset = offset + 1
                    return parts.joinToString(".") to resumeOffset
                }
                (len and 0xC0) == 0xC0 -> {
                    if (offset + 1 >= limit) return null
                    val ptr = ((len and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                    if (!jumped) resumeOffset = offset + 2
                    jumped = true
                    offset = ptr
                }
                else -> {
                    val strStart = offset + 1
                    if (strStart + len > limit) return null
                    parts += String(data, strStart, len, Charsets.UTF_8)
                    offset = strStart + len
                }
            }
        }
        return null
    }
}
