package com.nuvio.app.features.servers.smb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

internal class JvmSmbNetworkDiscovery(
    private val acquireMulticastLock: () -> (() -> Unit) = { {} },
) : SmbNetworkDiscovery {
    override val isSupported: Boolean = true

    override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = channelFlow {
        val discovered = ConcurrentHashMap<String, DiscoveredSmbServer>()
        val updates = Channel<Unit>(Channel.CONFLATED)

        fun publishServer(incoming: DiscoveredSmbServer) {
            val key = "${incoming.host.lowercase()}:${incoming.port}"
            discovered.compute(key) { _, existing -> mergeDiscoveredServer(existing, incoming) }
            updates.trySend(Unit)
        }

        val emitter = launch {
            for (ignored in updates) {
                trySend(sortedSnapshot(discovered.values))
            }
        }

        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                launch(Dispatchers.IO) {
                    runMdnsDiscovery(timeoutMs, ::publishServer)
                }
                launch(Dispatchers.IO) {
                    runLanScanAndNetbiosDiscovery(::publishServer)
                }
            }
        }

        updates.close()
        emitter.join()
        trySend(sortedSnapshot(discovered.values))
    }

    private fun runMdnsDiscovery(
        timeoutMs: Long,
        onServer: (DiscoveredSmbServer) -> Unit,
    ) {
        val releaseLock = acquireMulticastLock()
        try {
            val mdnsGroup = runCatching { InetAddress.getByName(MDNS_GROUP_IP) }.getOrNull() ?: return
            val quQuery = buildMdnsPtrQuery(unicastResponse = true)
            val qmQuery = buildMdnsPtrQuery(unicastResponse = false)

            DatagramSocket().use { unicastSocket ->
                unicastSocket.soTimeout = 350
                runCatching { unicastSocket.send(DatagramPacket(quQuery, quQuery.size, mdnsGroup, MDNS_PORT)) }

                val multicastSocket = runCatching {
                    MulticastSocket(MDNS_PORT).apply {
                        reuseAddress = true
                        soTimeout = 350
                        @Suppress("DEPRECATION")
                        joinGroup(mdnsGroup)
                        send(DatagramPacket(qmQuery, qmQuery.size, mdnsGroup, MDNS_PORT))
                    }
                }.getOrNull()

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                val packet = DatagramPacket(buf, buf.size)

                while (System.currentTimeMillis() < deadline) {
                    runCatching {
                        unicastSocket.receive(packet)
                        emitMdnsPacket(buf, packet.length, packet.address, onServer)
                    }
                    if (multicastSocket != null) {
                        runCatching {
                            multicastSocket.receive(packet)
                            emitMdnsPacket(buf, packet.length, packet.address, onServer)
                        }
                    }
                }
                runCatching { multicastSocket?.close() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // mDNS is best-effort alongside LAN scan
        } finally {
            releaseLock()
        }
    }

    private fun emitMdnsPacket(
        buf: ByteArray,
        length: Int,
        senderAddress: InetAddress?,
        onServer: (DiscoveredSmbServer) -> Unit,
    ) {
        for (server in parseMdnsResponse(buf, length)) {
            val resolvedHost = resolveHostIfLocalName(server.host) ?: senderAddress?.hostAddress ?: server.host
            onServer(server.copy(host = resolvedHost))
        }
    }

    private suspend fun runLanScanAndNetbiosDiscovery(
        onServer: (DiscoveredSmbServer) -> Unit,
    ) = coroutineScope {
        val subnets = findCandidateSubnets()
        if (subnets.isEmpty()) return@coroutineScope
        val semaphore = Semaphore(LAN_PROBE_CONCURRENCY)

        val candidates = buildList {
            for ((prefix, localLastOctet) in subnets) {
                for (octet in 1..254) {
                    if (octet == localLastOctet) continue
                    add("$prefix.$octet")
                }
            }
        }

        candidates.map { ip ->
            async(Dispatchers.IO) {
                val reachable = semaphore.withPermit { probeTcpPort(ip, SMB_DEFAULT_PORT, SMB_PROBE_TIMEOUT_MS) }
                if (!reachable) return@async
                onServer(
                    DiscoveredSmbServer(
                        host = ip,
                        port = SMB_DEFAULT_PORT,
                        name = ip,
                        sources = setOf(SmbDiscoverySource.LAN_SCAN),
                    ),
                )
                val nbName = queryNetbiosName(ip)
                if (!nbName.isNullOrBlank()) {
                    onServer(
                        DiscoveredSmbServer(
                            host = ip,
                            port = SMB_DEFAULT_PORT,
                            name = nbName,
                            sources = setOf(SmbDiscoverySource.NETBIOS, SmbDiscoverySource.LAN_SCAN),
                        ),
                    )
                    return@async
                }
                val rdnsName = runCatching {
                    val hostName = InetAddress.getByName(ip).canonicalHostName
                    if (hostName.isNotBlank() && hostName != ip) {
                        hostName.substringBefore('.')
                    } else {
                        null
                    }
                }.getOrNull()
                if (!rdnsName.isNullOrBlank()) {
                    onServer(
                        DiscoveredSmbServer(
                            host = ip,
                            port = SMB_DEFAULT_PORT,
                            name = rdnsName,
                            sources = setOf(SmbDiscoverySource.LAN_SCAN),
                        ),
                    )
                }
            }
        }.awaitAll()
    }

    private data class CandidateSubnet(
        val prefix: String,
        val localOctet: Int,
        val priority: Int,
    )

    private fun findCandidateSubnets(): List<CandidateSubnet> {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        val found = mutableListOf<CandidateSubnet>()
        for (iface in interfaces) {
            val isUp = runCatching { iface.isUp && !iface.isLoopback && !iface.isPointToPoint }.getOrDefault(false)
            if (!isUp) continue
            val ifaceName = iface.name.lowercase()
            val virtual = VIRTUAL_INTERFACE_PREFIXES.any { ifaceName.startsWith(it) }
            val addrs = runCatching { iface.inetAddresses.toList() }.getOrNull().orEmpty()
            for (addr in addrs) {
                val v4 = addr as? Inet4Address ?: continue
                if (!v4.isSiteLocalAddress || v4.isLoopbackAddress) continue
                val bytes = v4.address
                val prefix = "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}"
                val localOctet = bytes[3].toInt() and 0xFF
                found += CandidateSubnet(prefix = prefix, localOctet = localOctet, priority = if (virtual) 1 else 0)
            }
        }
        return found
            .sortedBy { it.priority }
            .distinctBy { it.prefix }
            .take(MAX_SUBNETS_TO_SCAN)
    }

    private fun probeTcpPort(host: String, port: Int, timeoutMs: Int): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)

    private fun queryNetbiosName(host: String): String? =
        runCatching {
            val query = buildNbstatQuery()
            DatagramSocket().use { socket ->
                socket.soTimeout = NBSTAT_TIMEOUT_MS
                socket.send(DatagramPacket(query, query.size, InetAddress.getByName(host), NBNS_PORT))
                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                parseNbstatResponse(buf, packet.length)
            }
        }.getOrNull()

    private fun resolveHostIfLocalName(host: String): String? {
        if (IPV4_REGEX.matches(host)) return host
        return runCatching {
            val addresses = InetAddress.getAllByName(host)
            addresses.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()
    }

    private fun sortedSnapshot(servers: Collection<DiscoveredSmbServer>): List<DiscoveredSmbServer> =
        servers.sortedWith(
            compareBy<DiscoveredSmbServer> { it.name.equals(it.host, ignoreCase = true) }
                .thenBy { it.displayTitle.lowercase() }
                .thenBy { it.host },
        )

    companion object {
        private const val MDNS_GROUP_IP = "224.0.0.251"
        private const val MDNS_PORT = 5353
        private const val NBNS_PORT = 137
        private const val SMB_PROBE_TIMEOUT_MS = 350
        private const val NBSTAT_TIMEOUT_MS = 250
        private const val LAN_PROBE_CONCURRENCY = 48
        private const val MAX_SUBNETS_TO_SCAN = 2
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val VIRTUAL_INTERFACE_PREFIXES = listOf("docker", "veth", "br-", "vmnet", "vboxnet", "utun", "tun", "tap", "wg")
    }
}

internal fun mergeDiscoveredServer(
    existing: DiscoveredSmbServer?,
    incoming: DiscoveredSmbServer,
): DiscoveredSmbServer {
    if (existing == null) return incoming
    val incomingFriendly = incoming.name.isNotBlank() && !incoming.name.equals(incoming.host, ignoreCase = true)
    val existingFriendly = existing.name.isNotBlank() && !existing.name.equals(existing.host, ignoreCase = true)
    val chosenName = when {
        incomingFriendly -> incoming.name
        existingFriendly -> existing.name
        else -> incoming.name.ifBlank { existing.name }
    }
    return existing.copy(
        name = chosenName,
        sources = existing.sources + incoming.sources,
    )
}

internal fun buildMdnsPtrQuery(
    serviceName: String = "_smb._tcp.local.",
    unicastResponse: Boolean = true,
): ByteArray {
    val out = ByteArrayOutputStream()
    // DNS Header (12 bytes): ID=0, Flags=0, QDCOUNT=1, AN=0, NS=0, AR=0
    out.write(0); out.write(0)
    out.write(0); out.write(0)
    out.write(0); out.write(1)
    out.write(0); out.write(0)
    out.write(0); out.write(0)
    out.write(0); out.write(0)

    for (label in serviceName.trim('.').split('.')) {
        val bytes = label.encodeToByteArray()
        out.write(bytes.size and 0x3F)
        out.write(bytes)
    }
    out.write(0) // root label
    // QTYPE = PTR (12)
    out.write(0); out.write(12)
    // QCLASS = IN (1) with optional QU bit (0x8000)
    out.write(if (unicastResponse) 0x80 else 0x00); out.write(1)
    return out.toByteArray()
}

internal fun parseMdnsResponse(
    packet: ByteArray,
    length: Int = packet.size,
): List<DiscoveredSmbServer> {
    if (length < 12 || length > packet.size) return emptyList()
    val flags = u16be(packet, 2)
    if ((flags and 0x8000) == 0) return emptyList() // not a DNS response

    val qdCount = u16be(packet, 4)
    val anCount = u16be(packet, 6)
    val nsCount = u16be(packet, 8)
    val arCount = u16be(packet, 10)
    val totalRr = anCount + nsCount + arCount
    if (totalRr <= 0) return emptyList()

    var offset = 12
    repeat(qdCount) {
        val nameEnd = skipDnsName(packet, length, offset) ?: return emptyList()
        offset = nameEnd + 4
        if (offset > length) return emptyList()
    }

    data class SrvRecord(val port: Int, val target: String)

    val ptrInstances = linkedSetOf<String>()
    val srvByInstance = mutableMapOf<String, SrvRecord>()
    val ipv4ByHost = mutableMapOf<String, String>()

    repeat(totalRr) {
        val (ownerName, afterName) = readDnsName(packet, length, offset) ?: return@repeat
        if (afterName + 10 > length) return@repeat
        val type = u16be(packet, afterName)
        val rdLength = u16be(packet, afterName + 8)
        val rdataStart = afterName + 10
        val rdataEnd = rdataStart + rdLength
        if (rdataEnd > length) return@repeat

        when (type) {
            12 -> { // PTR
                readDnsName(packet, length, rdataStart)?.first?.let { target ->
                    if (ownerName.equals("_smb._tcp.local", ignoreCase = true) ||
                        target.endsWith("._smb._tcp.local", ignoreCase = true)
                    ) {
                        ptrInstances += target
                    }
                }
            }
            33 -> { // SRV
                if (rdLength >= 7) {
                    val port = u16be(packet, rdataStart + 4)
                    readDnsName(packet, length, rdataStart + 6)?.first?.let { target ->
                        srvByInstance[ownerName.lowercase()] = SrvRecord(port = port, target = target)
                        if (ownerName.endsWith("._smb._tcp.local", ignoreCase = true)) {
                            ptrInstances += ownerName
                        }
                    }
                }
            }
            1 -> { // A (IPv4)
                if (rdLength == 4) {
                    val ip = "${packet[rdataStart].toInt() and 0xFF}.${packet[rdataStart + 1].toInt() and 0xFF}.${packet[rdataStart + 2].toInt() and 0xFF}.${packet[rdataStart + 3].toInt() and 0xFF}"
                    ipv4ByHost.putIfAbsent(ownerName.lowercase(), ip)
                }
            }
        }
        offset = rdataEnd
    }

    return ptrInstances.mapNotNull { instanceName ->
        val srv = srvByInstance[instanceName.lowercase()] ?: return@mapNotNull null
        val ipOrHost = ipv4ByHost[srv.target.lowercase()] ?: srv.target
        val friendlyName = instanceName
            .removeSuffixIgnoreCase("._smb._tcp.local")
            .unescapeDnsSdName()
            .ifBlank { srv.target.removeSuffixIgnoreCase(".local") }
        DiscoveredSmbServer(
            host = ipOrHost,
            port = srv.port.takeIf { it in 1..65535 } ?: SMB_DEFAULT_PORT,
            name = friendlyName,
            sources = setOf(SmbDiscoverySource.MDNS),
        )
    }
}

internal fun buildNbstatQuery(transactionId: Int = 0x1337): ByteArray {
    val out = ByteArrayOutputStream(50)
    // Header: txId, flags=0, QDCOUNT=1, AN=0, NS=0, AR=0
    out.write((transactionId ushr 8) and 0xFF); out.write(transactionId and 0xFF)
    out.write(0); out.write(0)
    out.write(0); out.write(1)
    out.write(0); out.write(0)
    out.write(0); out.write(0)
    out.write(0); out.write(0)
    // Encoded NetBIOS wildcard "*": length 32 + 'C','K' + 30*'A' + nul
    out.write(32)
    out.write('C'.code)
    out.write('K'.code)
    repeat(30) { out.write('A'.code) }
    out.write(0)
    // QTYPE = NBSTAT (0x0021), QCLASS = IN (0x0001)
    out.write(0); out.write(0x21)
    out.write(0); out.write(0x01)
    return out.toByteArray()
}

internal fun parseNbstatResponse(
    packet: ByteArray,
    length: Int = packet.size,
): String? {
    if (length < 57 || length > packet.size) return null
    val flags = u16be(packet, 2)
    if ((flags and 0x8000) == 0) return null
    val anCount = u16be(packet, 6)
    if (anCount <= 0) return null

    var offset = 12
    val qdCount = u16be(packet, 4)
    repeat(qdCount) {
        val afterName = skipDnsName(packet, length, offset) ?: return null
        offset = afterName + 4
        if (offset > length) return null
    }

    val afterAnswerName = skipDnsName(packet, length, offset) ?: return null
    if (afterAnswerName + 11 > length) return null
    val type = u16be(packet, afterAnswerName)
    val rdLength = u16be(packet, afterAnswerName + 8)
    val rdataStart = afterAnswerName + 10
    if (type != 0x0021 || rdataStart + rdLength > length || rdLength < 1) return null

    val numNames = packet[rdataStart].toInt() and 0xFF
    val tableStart = rdataStart + 1
    var fileServerName: String? = null
    var workstationName: String? = null

    for (i in 0 until numNames) {
        val entryOffset = tableStart + i * 18
        if (entryOffset + 18 > rdataStart + rdLength) break
        val suffix = packet[entryOffset + 15].toInt() and 0xFF
        val nameFlags = u16be(packet, entryOffset + 16)
        val isGroup = (nameFlags and 0x8000) != 0
        if (isGroup) continue

        val rawName = packet.copyOfRange(entryOffset, entryOffset + 15)
            .toString(Charsets.US_ASCII)
            .trim { it <= ' ' || it == '\u0000' }
        if (rawName.isBlank() || rawName.startsWith("__MSBROWSE__")) continue

        if (suffix == 0x20 && fileServerName == null) {
            fileServerName = rawName
        } else if (suffix == 0x00 && workstationName == null) {
            workstationName = rawName
        }
    }
    return fileServerName ?: workstationName
}

private fun u16be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun skipDnsName(packet: ByteArray, length: Int, start: Int): Int? {
    var pos = start
    var jumps = 0
    while (pos < length) {
        val len = packet[pos].toInt() and 0xFF
        if (len == 0) return pos + 1
        if ((len and 0xC0) == 0xC0) {
            if (pos + 1 >= length) return null
            return pos + 2
        }
        pos += 1 + len
        if (++jumps > 128) return null
    }
    return null
}

private fun readDnsName(packet: ByteArray, length: Int, start: Int): Pair<String, Int>? {
    val labels = mutableListOf<String>()
    var pos = start
    var afterInitialName = -1
    var steps = 0
    val visitedOffsets = mutableSetOf<Int>()

    while (pos < length) {
        if (!visitedOffsets.add(pos)) return null
        val len = packet[pos].toInt() and 0xFF
        when {
            len == 0 -> {
                if (afterInitialName < 0) afterInitialName = pos + 1
                return labels.joinToString(".") to afterInitialName
            }
            (len and 0xC0) == 0xC0 -> {
                if (pos + 1 >= length) return null
                if (afterInitialName < 0) afterInitialName = pos + 2
                pos = ((len and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
            }
            else -> {
                val end = pos + 1 + len
                if (end > length) return null
                labels += packet.copyOfRange(pos + 1, end).decodeToString()
                pos = end
            }
        }
        if (++steps > 128) return null
    }
    return null
}

private fun String.removeSuffixIgnoreCase(suffix: String): String =
    if (endsWith(suffix, ignoreCase = true)) substring(0, length - suffix.length) else this

private fun String.unescapeDnsSdName(): String =
    replace("\\032", " ").replace("\\.", ".")
