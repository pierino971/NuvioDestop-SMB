package com.nuvio.app.features.servers.tailscale

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class TailscaleConnectionState {
    UNAVAILABLE,
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    CONNECTED,
    ERROR,
}

@Serializable
data class TailscalePeer(
    @SerialName("hostName") val hostName: String = "",
    @SerialName("dnsName") val dnsName: String = "",
    @SerialName("tailscaleIp") val tailscaleIp: String = "",
    @SerialName("online") val online: Boolean = false,
    @SerialName("os") val os: String = "",
    @SerialName("routes") val routes: List<String> = emptyList(),
) {
    val displayName: String
        get() = hostName.trim().ifBlank {
            dnsName.trim().trimEnd('.').substringBefore('.').ifBlank { tailscaleIp }
        }
}

internal data class TailscaleBridgeEndpoint(
    val controlBaseUrl: String,
    val socksPort: Int,
    val authToken: String,
    val stateDir: String,
)

data class TailscaleUiState(
    val isSupported: Boolean = false,
    val state: TailscaleConnectionState = TailscaleConnectionState.STOPPED,
    val authUrl: String? = null,
    val selfIp: String? = null,
    val hostname: String? = null,
    val tailnetName: String? = null,
    val socksPort: Int? = null,
    val peers: List<TailscalePeer> = emptyList(),
    val errorMessage: String? = null,
    val recentLogs: List<String> = emptyList(),
) {
    val onlinePeersCount: Int
        get() = peers.count { it.online }
}

private val IPV4_TAILSCALE_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

/**
 * Returns true when [host] belongs to Tailscale's CGNAT IPv4 range (`100.64.0.0/10`),
 * Tailscale ULA IPv6 range (`fd7a:115c:a1e0::/48`), MagicDNS (`.ts.net`), matches a known peer,
 * or falls inside any subnet CIDR advertised in `peer.routes`.
 */
internal fun isTailscaleHost(
    host: String,
    knownPeers: List<TailscalePeer> = emptyList(),
): Boolean {
    val cleaned = host.trim()
        .removePrefix("[")
        .removeSuffix("]")
        .trimEnd('.')
        .lowercase()
    if (cleaned.isEmpty()) return false
    if (cleaned.endsWith(".ts.net")) return true
    if (cleaned.startsWith("fd7a:115c:a1e0:")) return true

    parseIpv4UInt(cleaned)?.let { addr ->
        val octets0 = (addr shr 24).toInt() and 0xFF
        val octets1 = (addr shr 16).toInt() and 0xFF
        if (octets0 == 100 && octets1 in 64..127) {
            return true
        }
    }

    return knownPeers.any { peer ->
        val peerDns = peer.dnsName.trim().trimEnd('.')
        val peerShortDns = peerDns.substringBefore('.')
        peer.tailscaleIp.equals(cleaned, ignoreCase = true) ||
            peer.hostName.equals(cleaned, ignoreCase = true) ||
            (peerDns.isNotEmpty() && peerDns.equals(cleaned, ignoreCase = true)) ||
            (peerShortDns.isNotEmpty() && peerShortDns.equals(cleaned, ignoreCase = true)) ||
            peer.routes.any { cidr ->
                val prefixLen = cidr.substringAfter('/', "").trim().toIntOrNull() ?: 0
                prefixLen > 0 && ipMatchesCidr(cleaned, cidr)
            }
    }
}

/**
 * Returns true when [host] is an overlay-only Tailscale address (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`,
 * `.ts.net`, or a peer's Tailscale IP / hostname / MagicDNS name) rather than a subnet-routed LAN IP.
 */
internal fun isTailscaleOverlayHost(
    host: String,
    knownPeers: List<TailscalePeer> = emptyList(),
): Boolean {
    val cleaned = host.trim()
        .removePrefix("[")
        .removeSuffix("]")
        .trimEnd('.')
        .lowercase()
    if (cleaned.isEmpty()) return false
    if (cleaned.endsWith(".ts.net")) return true
    if (cleaned.startsWith("fd7a:115c:a1e0:")) return true
    parseIpv4UInt(cleaned)?.let { addr ->
        val octets0 = (addr shr 24).toInt() and 0xFF
        val octets1 = (addr shr 16).toInt() and 0xFF
        if (octets0 == 100 && octets1 in 64..127) {
            return true
        }
    }
    return knownPeers.any { peer ->
        val peerDns = peer.dnsName.trim().trimEnd('.')
        val peerShortDns = peerDns.substringBefore('.')
        peer.tailscaleIp.equals(cleaned, ignoreCase = true) ||
            peer.hostName.equals(cleaned, ignoreCase = true) ||
            (peerDns.isNotEmpty() && peerDns.equals(cleaned, ignoreCase = true)) ||
            (peerShortDns.isNotEmpty() && peerShortDns.equals(cleaned, ignoreCase = true))
    }
}

internal fun ipMatchesCidr(ip: String, cidr: String): Boolean {
    val slash = cidr.indexOf('/')
    if (slash <= 0 || slash >= cidr.length - 1) return false
    val netStr = cidr.substring(0, slash).trim().removePrefix("[").removeSuffix("]")
    val prefixLen = cidr.substring(slash + 1).trim().toIntOrNull() ?: return false

    val ip4 = parseIpv4UInt(ip)
    val net4 = parseIpv4UInt(netStr)
    if (ip4 != null && net4 != null) {
        if (prefixLen !in 0..32) return false
        if (prefixLen == 0) return true
        if (prefixLen == 32) return ip4 == net4
        val mask = 0xFFFFFFFFu shl (32 - prefixLen)
        return (ip4 and mask) == (net4 and mask)
    }

    val ip6 = parseIpv6Bytes(ip)
    val net6 = parseIpv6Bytes(netStr)
    if (ip6 != null && net6 != null) {
        if (prefixLen !in 0..128) return false
        val fullBytes = prefixLen / 8
        val remBits = prefixLen % 8
        for (i in 0 until fullBytes) {
            if (ip6[i] != net6[i]) return false
        }
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((ip6[fullBytes].toInt() and mask) != (net6[fullBytes].toInt() and mask)) return false
        }
        return true
    }
    return false
}

private fun parseIpv4UInt(host: String): UInt? {
    val match = IPV4_TAILSCALE_REGEX.matchEntire(host.trim()) ?: return null
    var result = 0u
    for (idx in 1..4) {
        val octet = match.groupValues[idx].toIntOrNull() ?: return null
        if (octet !in 0..255) return null
        result = (result shl 8) or octet.toUInt()
    }
    return result
}

private fun parseIpv6Bytes(host: String): ByteArray? {
    val cleaned = host.trim().substringBefore('%').lowercase()
    if (':' !in cleaned) return null
    val doubleColonParts = cleaned.split("::", limit = 3)
    if (doubleColonParts.size > 2) return null

    fun parseGroups(segment: String): List<Int>? {
        if (segment.isEmpty()) return emptyList()
        val tokens = segment.split(':')
        val groups = ArrayList<Int>(8)
        for (i in tokens.indices) {
            val token = tokens[i]
            if ('.' in token) {
                if (i != tokens.lastIndex) return null
                val v4 = parseIpv4UInt(token) ?: return null
                groups += ((v4 shr 16) and 0xFFFFu).toInt()
                groups += (v4 and 0xFFFFu).toInt()
            } else {
                if (token.isEmpty() || token.length > 4) return null
                val hextet = token.toIntOrNull(16) ?: return null
                groups += hextet
            }
        }
        return groups
    }

    val hextets = if (doubleColonParts.size == 2) {
        val left = parseGroups(doubleColonParts[0]) ?: return null
        val right = parseGroups(doubleColonParts[1]) ?: return null
        val missing = 8 - (left.size + right.size)
        if (missing < 1) return null
        buildList(8) {
            addAll(left)
            repeat(missing) { add(0) }
            addAll(right)
        }
    } else {
        val full = parseGroups(cleaned) ?: return null
        if (full.size != 8) return null
        full
    }

    val bytes = ByteArray(16)
    for (i in 0 until 8) {
        bytes[i * 2] = ((hextets[i] ushr 8) and 0xFF).toByte()
        bytes[i * 2 + 1] = (hextets[i] and 0xFF).toByte()
    }
    return bytes
}

/**
 * Resolves a Tailscale peer's hostname or MagicDNS FQDN to its `100.x.y.z` Tailscale IPv4 address.
 * Returns null if [host] is already an IP literal or no matching peer IP is known.
 */
internal fun resolveTailscalePeerIp(
    host: String,
    knownPeers: List<TailscalePeer>,
): String? {
    val cleaned = host.trim()
        .removePrefix("[")
        .removeSuffix("]")
        .trimEnd('.')
        .lowercase()
    if (cleaned.isEmpty()) return null
    if (IPV4_TAILSCALE_REGEX.matches(cleaned) || cleaned.contains(':')) return null
    val matching = knownPeers.filter { peer ->
        val peerDns = peer.dnsName.trim().trimEnd('.')
        val peerShortDns = peerDns.substringBefore('.')
        peer.hostName.equals(cleaned, ignoreCase = true) ||
            (peerDns.isNotEmpty() && peerDns.equals(cleaned, ignoreCase = true)) ||
            (peerShortDns.isNotEmpty() && peerShortDns.equals(cleaned, ignoreCase = true))
    }
    val chosen = matching.firstOrNull { it.online && it.tailscaleIp.isNotBlank() }
        ?: matching.firstOrNull { it.tailscaleIp.isNotBlank() }
    return chosen?.tailscaleIp?.trim()?.takeIf { it.isNotEmpty() }
}
