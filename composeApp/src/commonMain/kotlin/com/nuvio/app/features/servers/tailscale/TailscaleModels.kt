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
) {
    val onlinePeersCount: Int
        get() = peers.count { it.online }
}

private val IPV4_TAILSCALE_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

/**
 * Returns true when [host] belongs to Tailscale's CGNAT IPv4 range (`100.64.0.0/10`),
 * Tailscale ULA IPv6 range (`fd7a:115c:a1e0::/48`), MagicDNS (`.ts.net`), or matches a known peer.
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

    IPV4_TAILSCALE_REGEX.matchEntire(cleaned)?.let { match ->
        val octets = (1..4).mapNotNull { idx -> match.groupValues[idx].toIntOrNull() }
        if (octets.size == 4 && octets.all { it in 0..255 }) {
            if (octets[0] == 100 && octets[1] in 64..127) {
                return true
            }
        }
    }

    return knownPeers.any { peer ->
        peer.tailscaleIp.equals(cleaned, ignoreCase = true) ||
            peer.hostName.equals(cleaned, ignoreCase = true) ||
            peer.dnsName.trimEnd('.').equals(cleaned, ignoreCase = true)
    }
}
