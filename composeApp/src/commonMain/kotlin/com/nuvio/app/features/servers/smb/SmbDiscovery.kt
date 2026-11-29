package com.nuvio.app.features.servers.smb

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal enum class SmbDiscoverySource {
    MDNS,
    NETBIOS,
    LAN_SCAN,
    TAILSCALE,
}

internal data class DiscoveredSmbServer(
    val host: String,
    val port: Int = SMB_DEFAULT_PORT,
    val name: String,
    val sources: Set<SmbDiscoverySource> = emptySet(),
    val subnetRoutes: List<String> = emptyList(),
) {
    val displayTitle: String
        get() = name.takeIf { it.isNotBlank() && !it.equals(host, ignoreCase = true) } ?: host

    val baseAddress: String
        get() = buildString {
            append("smb://")
            if (':' in host) {
                append('[').append(host).append(']')
            } else {
                append(host)
            }
            if (port != SMB_DEFAULT_PORT) {
                append(':')
                append(port)
            }
        }
}

internal data class SmbDiscoveredShare(
    val name: String,
    val comment: String = "",
)

internal interface SmbNetworkDiscovery {
    val isSupported: Boolean

    fun discoverServers(timeoutMs: Long = 2_000L): Flow<List<DiscoveredSmbServer>>
}

internal object EmptySmbNetworkDiscovery : SmbNetworkDiscovery {
    override val isSupported: Boolean = false

    override fun discoverServers(timeoutMs: Long): Flow<List<DiscoveredSmbServer>> = emptyFlow()
}
