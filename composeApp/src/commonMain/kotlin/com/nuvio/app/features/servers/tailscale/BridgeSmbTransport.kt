package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.servers.smb.SMB_DEFAULT_PORT
import com.nuvio.app.features.servers.smb.SmbConnectionCheck
import com.nuvio.app.features.servers.smb.SmbCredentials
import com.nuvio.app.features.servers.smb.SmbDiscoveredShare
import com.nuvio.app.features.servers.smb.SmbFileEntry
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbStreamHandle
import com.nuvio.app.features.servers.smb.SmbTransport
import io.ktor.client.HttpClient
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * [SmbTransport] implementation backed by the local loopback `tsbridge` HTTP/SMB server.
 * Used by iOS/iPadOS (where `smbj` is unavailable) so both LAN and Tailscale SMB shares work identically.
 */
internal class BridgeSmbTransport(
    private val endpointProvider: suspend () -> TailscaleBridgeEndpoint,
    private val httpClient: HttpClient? = null,
) : SmbTransport {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clientLock = SynchronizedObject()
    private val sharedHttpLazy = lazy { httpClient ?: createApiHttpClient() }
    private var cachedEndpoint: TailscaleBridgeEndpoint? = null
    private var cachedClient: TailscaleBridgeClient? = null

    override val isSupported: Boolean
        get() = TailscalePlatformBridge.isSupported || httpClient != null

    private suspend fun client(): TailscaleBridgeClient {
        val endpoint = endpointProvider()
        return synchronized(clientLock) {
            val existing = cachedClient
            if (existing != null && cachedEndpoint == endpoint) {
                existing
            } else {
                TailscaleBridgeClient(endpoint = endpoint, http = sharedHttpLazy.value).also {
                    cachedEndpoint = endpoint
                    cachedClient = it
                }
            }
        }
    }

    override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck {
        val serverName = client().smbTest(location, credentials)
        return SmbConnectionCheck(serverName = serverName.ifBlank { location.defaultDisplayName })
    }

    override suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): List<SmbFileEntry> = client().smbList(location, credentials, relativePath)

    override suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int,
    ): String? = client().smbReadText(location, credentials, relativePath, maxBytes)

    override suspend fun listShares(
        host: String,
        port: Int,
        credentials: SmbCredentials,
    ): List<SmbDiscoveredShare> = client().smbListShares(
        host = host,
        port = port.takeIf { it > 0 } ?: SMB_DEFAULT_PORT,
        credentials = credentials,
    )

    override suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?,
    ): SmbStreamHandle = client().smbOpenStream(
        connectionId = connectionId,
        location = location,
        credentials = credentials,
        relativePath = relativePath,
        fileName = fileName,
    )

    override fun releaseStream(token: String) {
        cleanupScope.launch {
            runCatching { client().smbReleaseStream(token) }
        }
    }

    override fun releaseConnectionStreams(connectionId: String) {
        cleanupScope.launch {
            runCatching { client().smbReleaseConnection(connectionId) }
        }
    }
}
