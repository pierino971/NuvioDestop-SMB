package com.nuvio.app.features.servers.tailscale

import co.touchlab.kermit.Logger
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random

internal actual object TailnetPlatformService {
    private val log = Logger.withTag("TailnetPlatformService")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { encodeDefaults = true }

    @Volatile
    private var lastUiState: TailscaleUiState? = null

    @Volatile
    private var lastBridgeClient: TailscaleBridgeClient? = null

    private var registerJob: Job? = null
    private var discoveryJob: Job? = null
    private var prewarmJob: Job? = null

    @Volatile
    private var lastRegisteredSignature: String? = null

    @Volatile
    private var lastDiscoveredPeerKey: String? = null

    @Volatile
    private var lastDiscoveryProbeAtMs: Long = 0L

    private const val PEER_REFRESH_INTERVAL_MS = 15_000L
    private const val LOCAL_SMB_CHANGE_DEBOUNCE_MS = 500L

    actual fun extraProviders(): List<ServerProvider> = listOf(TailnetPeerProvider.shared)

    actual fun onTailscaleConnected(
        uiState: TailscaleUiState,
        bridgeClient: TailscaleBridgeClient?,
        socksEndpoint: Pair<Int, String>?,
    ) {
        lastUiState = uiState
        if (bridgeClient != null) {
            lastBridgeClient = bridgeClient
        }
        scheduleHostRegistration(forceRestart = false)
        if (socksEndpoint != null) {
            val onlineRemotePeers = uiState.peers.filter { peer ->
                peer.online &&
                    peer.tailscaleIp.isNotBlank() &&
                    !isSelfPeer(peer, uiState)
            }
            val peerSignature = onlineRemotePeers
                .joinToString(",") { "${it.tailscaleIp}|${it.hostName}" }
            val now = System.currentTimeMillis()
            val peersChanged = peerSignature != lastDiscoveredPeerKey
            val periodicRefreshDue = onlineRemotePeers.isNotEmpty() &&
                now - lastDiscoveryProbeAtMs >= PEER_REFRESH_INTERVAL_MS
            if (peersChanged) {
                lastDiscoveredPeerKey = peerSignature
                lastDiscoveryProbeAtMs = now
                schedulePeerDiscovery(uiState, cancelInFlight = true)
            } else if (periodicRefreshDue && discoveryJob?.isActive != true) {
                lastDiscoveryProbeAtMs = now
                schedulePeerDiscovery(uiState, cancelInFlight = false)
            }
        }
    }

    actual fun onTailscaleDisconnected() {
        registerJob?.cancel()
        discoveryJob?.cancel()
        prewarmJob?.cancel()
        lastUiState = null
        lastBridgeClient = null
        lastRegisteredSignature = null
        lastDiscoveredPeerKey = null
        lastDiscoveryProbeAtMs = 0L
        NuvioTailnetHostServer.shared.shutdown()
        TailnetRemoteProxyServer.shared.shutdown()
        scope.launch {
            runCatching {
                ServerRepository.ensureLoaded()
                ServerRepository.uiState.value.connections
                    .filter { it.providerId == TAILNET_PEER_PROVIDER_ID }
                    .forEach { conn ->
                        LibraryRepository.removeServerConnectionItems(conn.id)
                    }
            }
        }
    }

    actual fun onLocalSmbChanged() {
        if (lastUiState?.state == TailscaleConnectionState.CONNECTED) {
            lastRegisteredSignature = null
            scheduleHostRegistration(forceRestart = true, debounceMs = LOCAL_SMB_CHANGE_DEBOUNCE_MS)
        }
    }

    actual fun onProfileLoaded() {
        val state = lastUiState ?: return
        if (state.state != TailscaleConnectionState.CONNECTED) return
        lastRegisteredSignature = null
        lastDiscoveredPeerKey = null
        lastDiscoveryProbeAtMs = 0L
        scheduleHostRegistration(forceRestart = true)
        schedulePeerDiscovery(state, cancelInFlight = true)
    }

    actual fun refreshPeers() {
        val state = lastUiState ?: return
        if (state.state != TailscaleConnectionState.CONNECTED) return
        lastDiscoveredPeerKey = null
        lastDiscoveryProbeAtMs = System.currentTimeMillis()
        schedulePeerDiscovery(state, cancelInFlight = true)
    }

    actual fun onServerConnectionStateChanged(connectionId: String) {
        scope.launch {
            runCatching {
                val connection = ServerRepository.connection(connectionId)
                if (connection == null || !connection.enabled) {
                    LibraryRepository.removeServerConnectionItems(connectionId)
                } else if (connection.providerId == TAILNET_PEER_PROVIDER_ID) {
                    TailnetPeerProvider.shared.syncSavedForConnection(connectionId)
                }
                ServerRepository.notifyIndexUpdated()
            }
        }
    }

    private fun scheduleHostRegistration(forceRestart: Boolean, debounceMs: Long = 0L) {
        val client = lastBridgeClient ?: return
        if (!forceRestart && registerJob?.isActive == true) return
        if (!forceRestart && lastRegisteredSignature != null) return
        if (forceRestart) {
            registerJob?.cancel()
        }
        registerJob = scope.launch(Dispatchers.IO) {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            runCatching {
                ServerRepository.ensureLoaded()
                val port = NuvioTailnetHostServer.shared.ensureStarted()
                val smbTarget = resolvePrimarySmbTarget()
                val sig = "$port|${smbTarget.orEmpty()}"
                if (sig != lastRegisteredSignature) {
                    client.registerTailnetHost(libraryPort = port, smbTarget = smbTarget)
                    lastRegisteredSignature = sig
                    log.i { "Registered Nuvio Tailnet host port=$port smbTarget=${smbTarget ?: "(default)"}" }
                }
                // Never force-decode large SMB indexes or trigger cold full re-scans at startup on low-RAM devices.
                val hasCachedSmb = ServerRepository.enabledConnections().any { conn ->
                    conn.providerId == SmbProvider.ID &&
                        conn.selectedLibraries.isNotEmpty() &&
                        SmbProvider.shared.catalogVersion(conn.id) > 0L
                }
                if (hasCachedSmb && prewarmJob?.isActive != true) {
                    prewarmJob = scope.launch(Dispatchers.IO) {
                        runCatching { SmbProvider.shared.syncAllEnabledConnectionsToSaved(autoIndexMissing = false) }
                            .onFailure { err ->
                                if (err is CancellationException) throw err
                                log.w(err) { "Failed background SMB saved-sync for Tailnet host" }
                            }
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                log.w(err) { "Failed to register Tailnet host listeners" }
            }
        }
    }

    private fun resolvePrimarySmbTarget(): String? {
        val firstSmb = ServerRepository.enabledConnections()
            .firstOrNull { it.providerId == SmbProvider.ID }
            ?: return null
        val loc = runCatching { SmbLocation.parse(firstSmb.address).location }.getOrNull() ?: return null
        return "${loc.host}:${loc.port}"
    }

    private fun schedulePeerDiscovery(uiState: TailscaleUiState, cancelInFlight: Boolean) {
        val candidates = uiState.peers.filter { peer ->
            peer.online &&
                peer.tailscaleIp.isNotBlank() &&
                !isSelfPeer(peer, uiState)
        }
        if (candidates.isEmpty()) return

        if (cancelInFlight) {
            discoveryJob?.cancel()
        } else if (discoveryJob?.isActive == true) {
            return
        }
        discoveryJob = scope.launch(Dispatchers.IO) {
            ServerRepository.ensureLoaded()
            TailnetRemoteProxyServer.shared.ensureStarted()
            val discovered = coroutineScope {
                candidates.map { peer ->
                    async {
                        runCatching {
                            peer to TailnetPeerProvider.shared.fetchManifest(peer.tailscaleIp, TAILNET_SERVICE_PORT)
                        }.getOrNull()
                    }
                }.awaitAll().filterNotNull()
            }

            for ((peer, manifest) in discovered) {
                upsertPeerConnection(peer, manifest)
            }
        }
    }

    private suspend fun upsertPeerConnection(
        peer: TailscalePeer,
        manifest: TailnetManifestDto,
    ) {
        val nodeKey = manifest.nodeId.takeIf { it.isNotBlank() } ?: peer.tailscaleIp
        val remoteServerId = "tailnet:$nodeKey"
        val existing = ServerRepository.uiState.value.connections.firstOrNull {
            it.providerId == TAILNET_PEER_PROVIDER_ID && it.remoteServerId == remoteServerId
        }
        if (manifest.connections.isEmpty()) {
            if (existing != null && existing.libraries.isNotEmpty()) {
                val cleared = existing.copy(libraries = emptyList())
                val existingToken = ServerRepository.tokenFor(existing.id).orEmpty()
                ServerRepository.store(cleared, existingToken)
                LibraryRepository.removeServerConnectionItems(existing.id)
                ServerRepository.notifyIndexUpdated()
            }
            return
        }
        val existingSelections = existing?.libraries?.associate { it.id to it.selected }.orEmpty()
        val multipleConnections = manifest.connections.size > 1
        val libraries = manifest.connections.flatMap { conn ->
            conn.libraries.map { lib ->
                val compoundId = TailnetPeerProvider.encodeCompound(conn.connectionId, lib.id)
                val libName = if (multipleConnections) "${conn.name} · ${lib.name}" else lib.name
                ServerLibrary(
                    id = compoundId,
                    name = libName,
                    kind = lib.kind,
                    selected = existingSelections[compoundId] ?: lib.selected,
                )
            }
        }
        val hostLabel = manifest.hostname.takeIf { it.isNotBlank() } ?: peer.displayName
        val connection = ServerConnection(
            id = existing?.id ?: newConnectionId(),
            providerId = TAILNET_PEER_PROVIDER_ID,
            name = "Tailscale · $hostLabel",
            address = "tailnet://${peer.tailscaleIp}:$TAILNET_SERVICE_PORT",
            remoteServerId = remoteServerId,
            remoteUserId = "tailnet",
            userName = hostLabel,
            credentialRef = existing?.credentialRef ?: newCredentialRef(),
            libraries = libraries,
            enabled = existing?.enabled ?: true,
            useCatalogMetadata = existing?.useCatalogMetadata ?: false,
            importWatchState = false,
        )
        val tokenJson = json.encodeToString(
            TailnetPeerTokenDto(
                peerHost = peer.tailscaleIp,
                servicePort = TAILNET_SERVICE_PORT,
                hostname = hostLabel,
                nodeId = nodeKey,
                catalogVersion = manifest.catalogVersion,
            ),
        )
        val existingToken = existing?.let { ServerRepository.tokenFor(it.id) }
        val unchanged = existing != null &&
            existingToken == tokenJson &&
            existing.libraries == libraries &&
            existing.address == connection.address &&
            existing.name == connection.name
        val needsInitialSavedSync = connection.enabled &&
            libraries.isNotEmpty() &&
            LibraryRepository.serverItemCount(connection.id) == 0
        if (unchanged && !needsInitialSavedSync) {
            return
        }
        if (!unchanged) {
            ServerRepository.store(connection, tokenJson)
        }
        if (connection.enabled) {
            runCatching { TailnetPeerProvider.shared.syncSavedForConnection(connection.id) }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    log.w(err) { "Failed syncing Tailnet library from $hostLabel" }
                }
        }
        ServerRepository.notifyIndexUpdated()
    }

    private fun isSelfPeer(peer: TailscalePeer, state: TailscaleUiState): Boolean {
        val selfIp = state.selfIp?.trim()
        if (!selfIp.isNullOrEmpty()) {
            return peer.tailscaleIp.equals(selfIp, ignoreCase = true)
        }
        val selfHost = state.hostname?.trim()
        if (!selfHost.isNullOrEmpty() && peer.hostName.equals(selfHost, ignoreCase = true)) {
            return true
        }
        return false
    }

    private fun newConnectionId(): String =
        "t" + (0 until 15).joinToString("") { Random.nextInt(16).toString(16) }

    private fun newCredentialRef(): String =
        "k" + (0 until 15).joinToString("") { Random.nextInt(16).toString(16) }
}
