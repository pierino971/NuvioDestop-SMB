package com.nuvio.app.features.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.getString
import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.DiscoveredSmbServer
import com.nuvio.app.features.servers.smb.SMB_DEFAULT_PORT
import com.nuvio.app.features.servers.smb.SmbDiscoveredShare
import com.nuvio.app.features.servers.smb.SmbDiscoverySource
import com.nuvio.app.features.servers.smb.SmbFilenameParser
import com.nuvio.app.features.servers.smb.SmbFolderConfig
import com.nuvio.app.features.servers.smb.SmbHostTarget
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.smb.normalizeSmbRelativePath
import com.nuvio.app.features.servers.smb.smbPathsOverlap
import com.nuvio.app.features.servers.smb.splitDomainAndUser
import com.nuvio.app.features.servers.tailscale.TailscaleConnectionState
import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import com.nuvio.app.features.servers.tailscale.TailscaleUiState
import kotlinx.coroutines.flow.StateFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_back
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.action_continue
import nuvio.composeapp.generated.resources.servers_connecting
import nuvio.composeapp.generated.resources.servers_error_auth
import nuvio.composeapp.generated.resources.servers_error_failed
import nuvio.composeapp.generated.resources.servers_error_forbidden
import nuvio.composeapp.generated.resources.servers_error_unreachable
import nuvio.composeapp.generated.resources.servers_error_unsupported
import nuvio.composeapp.generated.resources.smb_address
import nuvio.composeapp.generated.resources.smb_address_hint
import nuvio.composeapp.generated.resources.smb_auto_add_saved
import nuvio.composeapp.generated.resources.smb_auto_add_saved_description
import nuvio.composeapp.generated.resources.smb_browse_empty
import nuvio.composeapp.generated.resources.smb_browse_subfolders
import nuvio.composeapp.generated.resources.smb_browse_up
import nuvio.composeapp.generated.resources.smb_config_copied
import nuvio.composeapp.generated.resources.smb_config_imported
import nuvio.composeapp.generated.resources.smb_config_invalid
import nuvio.composeapp.generated.resources.smb_content_mixed
import nuvio.composeapp.generated.resources.smb_content_movies
import nuvio.composeapp.generated.resources.smb_content_series
import nuvio.composeapp.generated.resources.smb_detected_none
import nuvio.composeapp.generated.resources.smb_detected_rescan
import nuvio.composeapp.generated.resources.smb_detected_scanning
import nuvio.composeapp.generated.resources.smb_detected_servers_title
import nuvio.composeapp.generated.resources.smb_detected_shares_auth_hint
import nuvio.composeapp.generated.resources.smb_detected_shares_empty_hint
import nuvio.composeapp.generated.resources.smb_detected_shares_loading
import nuvio.composeapp.generated.resources.smb_detected_shares_title
import nuvio.composeapp.generated.resources.smb_display_name
import nuvio.composeapp.generated.resources.smb_display_name_hint
import nuvio.composeapp.generated.resources.smb_domain_optional
import nuvio.composeapp.generated.resources.smb_error_address
import nuvio.composeapp.generated.resources.smb_export_config
import nuvio.composeapp.generated.resources.smb_find_shares
import nuvio.composeapp.generated.resources.smb_folder_browse_only_description
import nuvio.composeapp.generated.resources.smb_folder_mode_browse_only
import nuvio.composeapp.generated.resources.smb_folder_mode_indexed
import nuvio.composeapp.generated.resources.smb_folder_root
import nuvio.composeapp.generated.resources.smb_folders_subtitle
import nuvio.composeapp.generated.resources.smb_folders_title
import nuvio.composeapp.generated.resources.smb_import_config
import nuvio.composeapp.generated.resources.smb_indexing
import nuvio.composeapp.generated.resources.smb_password_optional
import nuvio.composeapp.generated.resources.smb_save_and_index
import nuvio.composeapp.generated.resources.smb_sign_in_subtitle
import nuvio.composeapp.generated.resources.smb_sign_in_title
import nuvio.composeapp.generated.resources.smb_username_optional
import nuvio.composeapp.generated.resources.smb_waiting_disk_wakeup
import nuvio.composeapp.generated.resources.tailscale_offline_peers_hint
import nuvio.composeapp.generated.resources.tailscale_peer_badge
import nuvio.composeapp.generated.resources.tailscale_subnet_route_hint
import org.jetbrains.compose.resources.stringResource

private val smbSignInLog = Logger.withTag("SmbSignInSheet")
private val smbBackgroundIndexScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private const val SMB_SHARE_DISCOVERY_TIMEOUT_MS = 55_000L
private const val SMB_FOLDER_DISCOVERY_TIMEOUT_MS = 55_000L
private const val SMB_CONNECT_TIMEOUT_MS = 75_000L
private const val SMB_SLOW_WAKE_HINT_DELAY_MS = 4_000L

private enum class SmbSignInStep {
    CREDENTIALS,
    FOLDERS,
}

private enum class SmbShareHint {
    AUTH_REQUIRED,
    EMPTY,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SmbSignInSheet(
    provider: SmbProvider,
    initialAddress: String,
    initialUsername: String,
    existingConnection: ServerConnection? = null,
    onConnected: (ServerConnection) -> Unit,
    onDismiss: () -> Unit,
    tailscaleUiState: StateFlow<TailscaleUiState> = TailscaleRepository.uiState,
) {
    val tokens = MaterialTheme.nuvio
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val initialSplit = remember(initialUsername) {
        if (initialUsername.equals("Guest", ignoreCase = true)) "" to "" else splitDomainAndUser(initialUsername)
    }

    var stepName by rememberSaveable { mutableStateOf(SmbSignInStep.CREDENTIALS.name) }
    val step = remember(stepName) {
        runCatching { SmbSignInStep.valueOf(stepName) }.getOrDefault(SmbSignInStep.CREDENTIALS)
    }
    var address by rememberSaveable { mutableStateOf(initialAddress) }
    var displayName by rememberSaveable { mutableStateOf(existingConnection?.name.orEmpty()) }
    var selectedServerFriendlyName by rememberSaveable { mutableStateOf<String?>(null) }
    var lastAutoDisplayName by rememberSaveable { mutableStateOf<String?>(null) }
    var username by rememberSaveable { mutableStateOf(initialSplit.second) }
    var password by remember { mutableStateOf("") }
    var domain by rememberSaveable { mutableStateOf(initialSplit.first) }
    var autoAddToSaved by rememberSaveable {
        mutableStateOf(existingConnection?.let { provider.isAutoAddToSavedEnabled(it.id) } ?: true)
    }
    var busy by remember { mutableStateOf(false) }
    var showSlowWakeHint by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<ServerFailure?>(null) }
    var activeActionJob by remember { mutableStateOf<Job?>(null) }

    var discoveredLocation by remember { mutableStateOf<SmbLocation?>(null) }
    var folders by remember { mutableStateOf<List<SmbFolderConfig>>(emptyList()) }
    var browseStack by remember { mutableStateOf<List<String>>(emptyList()) }
    var browseEntries by remember { mutableStateOf<List<SmbFolderConfig>>(emptyList()) }

    var scanningNetwork by remember { mutableStateOf(false) }
    var discoveredServers by remember { mutableStateOf<List<DiscoveredSmbServer>>(emptyList()) }
    var scanTrigger by remember {
        mutableStateOf(if (existingConnection == null && provider.supportsNetworkDiscovery) 1 else 0)
    }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var selectedHostTarget by remember { mutableStateOf<SmbHostTarget?>(null) }
    var selectedHostLabel by remember { mutableStateOf<String?>(null) }
    var loadingShares by remember { mutableStateOf(false) }
    var discoveredShares by remember { mutableStateOf<List<SmbDiscoveredShare>>(emptyList()) }
    var shareHint by remember { mutableStateOf<SmbShareHint?>(null) }
    var shareFetchJob by remember { mutableStateOf<Job?>(null) }
    var shareFetchToken by remember { mutableStateOf(0L) }
    val tailscaleState by tailscaleUiState.collectAsStateWithLifecycle()
    val tailscaleServers = remember(tailscaleState.state, tailscaleState.peers, tailscaleState.selfIp) {
        if (tailscaleState.state != TailscaleConnectionState.CONNECTED) {
            emptyList()
        } else {
            tailscaleState.peers
                .filter {
                    it.online &&
                        it.tailscaleIp.isNotBlank() &&
                        !it.tailscaleIp.equals(tailscaleState.selfIp, ignoreCase = true)
                }
                .map { peer ->
                    DiscoveredSmbServer(
                        host = peer.tailscaleIp,
                        port = SMB_DEFAULT_PORT,
                        name = peer.displayName,
                        sources = setOf(SmbDiscoverySource.TAILSCALE),
                        subnetRoutes = peer.routes,
                    )
                }
        }
    }
    val offlineTailscalePeers = remember(tailscaleState.state, tailscaleState.peers, tailscaleState.selfIp) {
        if (tailscaleState.state != TailscaleConnectionState.CONNECTED) {
            emptyList()
        } else {
            tailscaleState.peers.filter {
                !it.online &&
                    it.tailscaleIp.isNotBlank() &&
                    !it.tailscaleIp.equals(tailscaleState.selfIp, ignoreCase = true)
            }
        }
    }
    val advertisedSubnetRoutes = remember(tailscaleState.state, tailscaleState.peers) {
        if (tailscaleState.state != TailscaleConnectionState.CONNECTED) {
            emptyList()
        } else {
            tailscaleState.peers
                .filter { it.online }
                .flatMap { it.routes }
                .distinct()
        }
    }
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val allDetectedServers = remember(discoveredServers, tailscaleServers) {
        val merged = linkedMapOf<String, DiscoveredSmbServer>()
        (discoveredServers + tailscaleServers).forEach { entry ->
            val key = "${entry.host.lowercase()}:${entry.port}"
            val prev = merged[key]
            merged[key] = if (prev == null) {
                entry
            } else {
                prev.copy(
                    name = prev.name.takeIf { !it.equals(prev.host, ignoreCase = true) } ?: entry.name,
                    sources = prev.sources + entry.sources,
                    subnetRoutes = (prev.subnetRoutes + entry.subnetRoutes).distinct(),
                )
            }
        }
        merged.values.toList()
    }

    fun canAutoUpdateDisplayName(): Boolean =
        existingConnection == null && (displayName.isBlank() || displayName == lastAutoDisplayName)

    fun setAutoDisplayName(value: String?) {
        if (!canAutoUpdateDisplayName()) return
        val next = value.orEmpty()
        displayName = next
        lastAutoDisplayName = next.takeIf { it.isNotEmpty() }
    }

    DisposableEffect(Unit) {
        onDispose {
            scanJob?.cancel()
            shareFetchJob?.cancel()
            activeActionJob?.cancel()
        }
    }

    LaunchedEffect(busy, loadingShares) {
        if (busy || loadingShares) {
            showSlowWakeHint = false
            delay(SMB_SLOW_WAKE_HINT_DELAY_MS)
            showSlowWakeHint = true
        } else {
            showSlowWakeHint = false
        }
    }

    LaunchedEffect(scanTrigger, step) {
        if (scanTrigger <= 0 || step != SmbSignInStep.CREDENTIALS || !provider.supportsNetworkDiscovery) {
            scanJob?.cancel()
            scanningNetwork = false
            return@LaunchedEffect
        }
        scanJob?.cancel()
        scanningNetwork = true
        val job = scope.launch {
            try {
                provider.discoverNetworkServers().collect { servers ->
                    discoveredServers = servers
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Manual address entry remains available
            } finally {
                scanningNetwork = false
            }
        }
        scanJob = job
    }

    fun fetchSharesForHost(targetAddress: String, hostLabel: String) {
        scanJob?.cancel()
        scanningNetwork = false
        shareFetchJob?.cancel()
        val requestToken = ++shareFetchToken
        loadingShares = true
        selectedHostLabel = hostLabel
        discoveredShares = emptyList()
        shareHint = null
        shareFetchJob = scope.launch {
            try {
                val (target, shares) = withTimeout(SMB_SHARE_DISCOVERY_TIMEOUT_MS) {
                    provider.discoverShares(
                        address = targetAddress,
                        username = username.trim(),
                        password = password,
                        domain = domain.trim(),
                        guest = username.isBlank() && password.isBlank(),
                    )
                }
                if (shareFetchToken != requestToken) return@launch
                selectedHostTarget = target
                discoveredShares = shares
                shareHint = if (shares.isEmpty()) SmbShareHint.EMPTY else null
            } catch (_: TimeoutCancellationException) {
                if (shareFetchToken != requestToken) return@launch
                shareHint = SmbShareHint.EMPTY
                error = ServerFailure.UNREACHABLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ServerException) {
                if (shareFetchToken != requestToken) return@launch
                shareHint = when (failure.failure) {
                    ServerFailure.AUTH_REQUIRED, ServerFailure.FORBIDDEN -> SmbShareHint.AUTH_REQUIRED
                    else -> SmbShareHint.EMPTY
                }
                if (failure.failure == ServerFailure.UNREACHABLE) {
                    error = ServerFailure.UNREACHABLE
                }
            } catch (_: Throwable) {
                if (shareFetchToken != requestToken) return@launch
                shareHint = SmbShareHint.EMPTY
            } finally {
                if (shareFetchToken == requestToken) {
                    loadingShares = false
                }
            }
        }
    }

    fun mergeWithExisting(loc: SmbLocation, found: List<SmbFolderConfig>): List<SmbFolderConfig> {
        val existing = existingConnection ?: return found
        if (!existing.remoteServerId.equals(loc.serverId, ignoreCase = true)) return found
        val existingLibraries = existing.libraries
        val prevByPath = existingLibraries.associateBy { normalizeSmbRelativePath(it.id).lowercase() }
        if (prevByPath.isEmpty()) return found
        val selectedIndexedPaths = existingLibraries
            .filter { it.selected && !it.browseOnly }
            .map { normalizeSmbRelativePath(it.id) }
        val merged = found.map { folder ->
            val normalizedPath = normalizeSmbRelativePath(folder.path)
            val prev = prevByPath[normalizedPath.lowercase()]
            if (prev != null) {
                folder.copy(
                    path = normalizedPath,
                    name = prev.name,
                    kind = prev.kind,
                    selected = prev.selected,
                    browseOnly = prev.browseOnly,
                )
            } else if (selectedIndexedPaths.any { smbPathsOverlap(it, normalizedPath) }) {
                folder.copy(path = normalizedPath, selected = false)
            } else {
                folder.copy(path = normalizedPath)
            }
        }
        val mergedPaths = merged.mapTo(mutableSetOf()) { it.path.lowercase() }
        val extraConfigured = existingLibraries
            .map { lib -> lib to normalizeSmbRelativePath(lib.id) }
            .filter { (_, path) -> path.lowercase() !in mergedPaths }
            .map { (lib, path) ->
                SmbFolderConfig(
                    path = path,
                    name = lib.name,
                    kind = lib.kind,
                    selected = lib.selected,
                    browseOnly = lib.browseOnly,
                )
            }
        return merged + extraConfigured
    }

    fun discover() {
        if (busy || address.isBlank()) return
        scanJob?.cancel()
        scanningNetwork = false
        shareFetchToken++
        shareFetchJob?.cancel()
        loadingShares = false
        activeActionJob?.cancel()
        busy = true
        error = null
        shareHint = null
        activeActionJob = scope.launch {
            try {
                val hostOnly = SmbLocation.parseHostOnly(address)
                if (hostOnly != null) {
                    selectedHostTarget = hostOnly
                    selectedHostLabel = hostOnly.host
                    discoveredShares = emptyList()
                    val (target, shares) = withTimeout(SMB_SHARE_DISCOVERY_TIMEOUT_MS) {
                        provider.discoverShares(
                            address = address,
                            username = username.trim(),
                            password = password,
                            domain = domain.trim(),
                            guest = username.isBlank() && password.isBlank(),
                        )
                    }
                    selectedHostTarget = target
                    selectedHostLabel = target.host
                    discoveredShares = shares
                    if (shares.isEmpty()) {
                        shareHint = SmbShareHint.EMPTY
                    }
                    return@launch
                }
                val (loc, found) = withTimeout(SMB_FOLDER_DISCOVERY_TIMEOUT_MS) {
                    provider.discoverFolders(
                        address = address,
                        username = username.trim(),
                        password = password,
                        domain = domain.trim(),
                        guest = username.isBlank() && password.isBlank(),
                    )
                }
                discoveredLocation = loc
                if (canAutoUpdateDisplayName()) {
                    setAutoDisplayName(loc.displayNameForHost(selectedServerFriendlyName))
                }
                folders = mergeWithExisting(loc, found)
                browseStack = emptyList()
                browseEntries = emptyList()
                stepName = SmbSignInStep.FOLDERS.name
            } catch (_: TimeoutCancellationException) {
                error = ServerFailure.UNREACHABLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ServerException) {
                if (SmbLocation.parseHostOnly(address) != null &&
                    (failure.failure == ServerFailure.AUTH_REQUIRED || failure.failure == ServerFailure.FORBIDDEN)
                ) {
                    selectedHostLabel = SmbLocation.parseHostOnly(address)?.host
                    shareHint = SmbShareHint.AUTH_REQUIRED
                }
                error = failure.failure
            } catch (_: Exception) {
                error = ServerFailure.FAILED
            } finally {
                busy = false
            }
        }
    }

    fun browseSubfolders(relativePath: String, targetStack: List<String>) {
        if (busy) return
        activeActionJob?.cancel()
        busy = true
        error = null
        activeActionJob = scope.launch {
            try {
                val entries = withTimeout(SMB_SHARE_DISCOVERY_TIMEOUT_MS) {
                    provider.listSubfolders(
                        address = address,
                        username = username.trim(),
                        password = password,
                        domain = domain.trim(),
                        guest = username.isBlank() && password.isBlank(),
                        relativePath = relativePath,
                    )
                }
                val existingByPath = folders.associateBy { it.path.lowercase() }
                browseStack = targetStack
                browseEntries = entries.map { entry ->
                    existingByPath[entry.relativePath.lowercase()] ?: SmbFolderConfig(
                        path = entry.relativePath,
                        name = entry.name,
                        kind = SmbFilenameParser.inferLibraryKindFromFolderName(entry.name),
                        selected = false,
                    )
                }
            } catch (_: TimeoutCancellationException) {
                error = ServerFailure.UNREACHABLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ServerException) {
                error = failure.failure
            } catch (_: Exception) {
                error = ServerFailure.FAILED
            } finally {
                busy = false
            }
        }
    }

    fun updateFolder(updated: SmbFolderConfig) {
        val nextFolders = applySmbFolderUpdate(folders, updated)
        folders = nextFolders
        if (browseStack.isNotEmpty()) {
            val updatedByPath = nextFolders.associateBy { it.path.lowercase() }
            browseEntries = browseEntries.map { entry ->
                updatedByPath[entry.path.lowercase()] ?: entry
            }
        }
    }

    fun saveAndConnect() {
        if (busy) return
        if (folders.none { it.selected }) return
        activeActionJob?.cancel()
        busy = true
        error = null
        val effectiveDisplayName = displayName.trim().let { current ->
            if (current.isEmpty() || current == lastAutoDisplayName) {
                discoveredLocation?.displayNameForHost(selectedServerFriendlyName) ?: current
            } else {
                current
            }
        }
        val connectAddress = address
        val connectUser = username.trim()
        val connectPass = password
        val connectDomain = domain.trim()
        val connectGuest = username.isBlank() && password.isBlank()
        val connectFolders = folders
        val connectAutoAdd = autoAddToSaved
        activeActionJob = scope.launch {
            try {
                val connection = withTimeout(SMB_CONNECT_TIMEOUT_MS) {
                    withContext(Dispatchers.Default) {
                        ServerRepository.connect(provider) {
                            provider.signIn(
                                address = connectAddress,
                                username = connectUser,
                                password = connectPass,
                                domain = connectDomain,
                                guest = connectGuest,
                                displayName = effectiveDisplayName,
                                customFolders = connectFolders,
                                autoAddToSaved = connectAutoAdd,
                            )
                        }
                    }
                }
                password = ""
                // Trigger initial indexing asynchronously ONLY if at least one indexed (non-browseOnly) folder is selected.
                if (connection.selectedLibraries.isNotEmpty()) {
                    smbBackgroundIndexScope.launch {
                        runCatching { provider.reindex(connection.id) }
                            .onFailure { err ->
                                if (err is CancellationException) throw err
                                smbSignInLog.w(err) { "Initial SMB indexing failed for ${connection.id}" }
                                com.nuvio.app.core.diagnostics.AppDiagnostics.recordError(
                                    "SmbSignInSheet",
                                    "Initial SMB indexing failed for ${connection.name}: ${err.message}",
                                    err,
                                )
                                val msg = com.nuvio.app.core.diagnostics.AppDiagnostics.userMessageFor(
                                    err,
                                    "SMB indexing failed for ${connection.name}",
                                )
                                NuvioToastController.show(msg)
                            }
                    }
                }
                dismissNuvioBottomSheet(sheetState) { onConnected(connection) }
            } catch (_: TimeoutCancellationException) {
                error = ServerFailure.UNREACHABLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ServerException) {
                error = failure.failure
            } catch (_: Exception) {
                error = ServerFailure.FAILED
            } finally {
                busy = false
            }
        }
    }

    NuvioModalBottomSheet(
        onDismissRequest = {
            scanJob?.cancel()
            shareFetchToken++
            shareFetchJob?.cancel()
            activeActionJob?.cancel()
            busy = false
            loadingShares = false
            onDismiss()
        },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .focusProperties { canFocus = false }
                .verticalScroll(rememberScrollState())
                .padding(
                    start = tokens.spacing.sheetPadding,
                    end = tokens.spacing.sheetPadding,
                    bottom = tokens.spacing.sheetPadding,
                ),
        ) {
            when (step) {
                SmbSignInStep.CREDENTIALS -> {
                    SheetHeader(
                        title = stringResource(Res.string.smb_sign_in_title),
                        subtitle = stringResource(Res.string.smb_sign_in_subtitle),
                    )
                    if (busy || loadingShares || scanningNetwork) {
                        Spacer(modifier = Modifier.height(NuvioTokens.Space.s12))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = tokens.colors.accent,
                            trackColor = tokens.colors.surface,
                        )
                        if (showSlowWakeHint && (busy || loadingShares)) {
                            Spacer(modifier = Modifier.height(NuvioTokens.Space.s6))
                            Text(
                                text = stringResource(Res.string.smb_waiting_disk_wakeup),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                    }
                    if (provider.supportsNetworkDiscovery || allDetectedServers.isNotEmpty() || offlineTailscalePeers.isNotEmpty() || advertisedSubnetRoutes.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
                        SmbDetectedNetworkSection(
                            servers = allDetectedServers,
                            scanning = scanningNetwork,
                            selectedHostLabel = selectedHostLabel,
                            enabled = !busy,
                            onRescan = {
                                if (!scanningNetwork) {
                                    discoveredServers = emptyList()
                                    scanTrigger++
                                }
                            },
                            onSelectServer = { server ->
                                address = server.baseAddress
                                val friendly = server.name
                                    .takeIf { it.isNotBlank() && !it.equals(server.host, ignoreCase = true) }
                                selectedServerFriendlyName = friendly
                                setAutoDisplayName(friendly)
                                error = null
                                fetchSharesForHost(server.baseAddress, server.displayTitle)
                            },
                        )
                        if (advertisedSubnetRoutes.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(NuvioTokens.Space.s6))
                            Text(
                                text = stringResource(
                                    Res.string.tailscale_subnet_route_hint,
                                    advertisedSubnetRoutes.joinToString(", "),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                        if (offlineTailscalePeers.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(NuvioTokens.Space.s6))
                            Text(
                                text = stringResource(
                                    Res.string.tailscale_offline_peers_hint,
                                    offlineTailscalePeers.joinToString(", ") { "${it.displayName} (${it.tailscaleIp})" },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
                    Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12)) {
                        val manualHostTarget = remember(address) { SmbLocation.parseHostOnly(address) }
                        OutlinedTextField(
                            value = address,
                            onValueChange = { nextAddress ->
                                address = nextAddress
                                error = null
                                val nextHost = SmbLocation.parseHostOnly(nextAddress)?.host
                                    ?: runCatching { SmbLocation.parse(nextAddress).location.host }.getOrNull()
                                if (nextAddress.isBlank() ||
                                    (selectedHostTarget != null && !nextHost.equals(selectedHostTarget?.host, ignoreCase = true))
                                ) {
                                    shareFetchToken++
                                    shareFetchJob?.cancel()
                                    loadingShares = false
                                    selectedHostTarget = null
                                    selectedHostLabel = null
                                    selectedServerFriendlyName = null
                                    discoveredShares = emptyList()
                                    shareHint = null
                                    setAutoDisplayName(null)
                                } else if (lastAutoDisplayName != null && displayName == lastAutoDisplayName) {
                                    val parsedLoc = runCatching { SmbLocation.parse(nextAddress).location }.getOrNull()
                                    if (parsedLoc != null) {
                                        setAutoDisplayName(parsedLoc.displayNameForHost(selectedServerFriendlyName))
                                    } else {
                                        setAutoDisplayName(selectedServerFriendlyName)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(Res.string.smb_address)) },
                            placeholder = { Text(stringResource(Res.string.smb_address_hint)) },
                            trailingIcon = if (manualHostTarget != null && !busy && !loadingShares) {
                                {
                                    TextButton(
                                        onClick = {
                                            error = null
                                            fetchSharesForHost(address, manualHostTarget.host)
                                        },
                                    ) {
                                        Text(
                                            text = stringResource(Res.string.smb_find_shares),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                            ),
                            shape = tokens.shapes.button,
                            colors = sheetFieldColors(),
                        )
                        if (loadingShares || discoveredShares.isNotEmpty() || shareHint != null) {
                            SmbDiscoveredSharesSection(
                                selectedHostLabel = selectedHostLabel,
                                loadingShares = loadingShares,
                                shares = discoveredShares,
                                shareHint = shareHint,
                                enabled = !busy,
                                onSelectShare = { share ->
                                    val hostInfo = selectedHostTarget ?: SmbLocation.parseHostOnly(address)
                                    if (hostInfo != null) {
                                        if (username.isBlank() && hostInfo.embeddedUsername.isNotBlank()) {
                                            username = hostInfo.embeddedUsername
                                        }
                                        if (password.isEmpty() && hostInfo.embeddedPassword.isNotEmpty()) {
                                            password = hostInfo.embeddedPassword
                                        }
                                        if (domain.isBlank() && hostInfo.embeddedDomain.isNotBlank()) {
                                            domain = hostInfo.embeddedDomain
                                        }
                                    }
                                    val base = hostInfo?.baseAddress ?: address.trim().trimEnd('/', '\\')
                                    val safeShareName = share.name.replace("%", "%25")
                                    val nextAddress = "$base/$safeShareName"
                                    address = nextAddress
                                    val parsedLoc = runCatching { SmbLocation.parse(nextAddress).location }.getOrNull()
                                    if (parsedLoc != null) {
                                        setAutoDisplayName(parsedLoc.displayNameForHost(selectedServerFriendlyName))
                                    }
                                    error = null
                                    shareHint = null
                                },
                            )
                        }
                        OutlinedTextField(
                            value = displayName,
                            onValueChange = {
                                displayName = it
                                if (it.isBlank()) {
                                    lastAutoDisplayName = null
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(Res.string.smb_display_name)) },
                            placeholder = { Text(stringResource(Res.string.smb_display_name_hint)) },
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Next,
                            ),
                            shape = tokens.shapes.button,
                            colors = sheetFieldColors(),
                        )
                        OutlinedTextField(
                            value = username,
                            onValueChange = {
                                username = it
                                error = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(Res.string.smb_username_optional)) },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next,
                            ),
                            shape = tokens.shapes.button,
                            colors = sheetFieldColors(),
                        )
                        SettingsSecretTextField(
                            value = password,
                            onValueChange = {
                                password = it
                                error = null
                            },
                            label = stringResource(Res.string.smb_password_optional),
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            shape = tokens.shapes.button,
                            colors = sheetFieldColors(),
                            imeAction = ImeAction.Next,
                        )
                        OutlinedTextField(
                            value = domain,
                            onValueChange = {
                                domain = it
                                error = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(Res.string.smb_domain_optional)) },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { discover() }),
                            shape = tokens.shapes.button,
                            colors = sheetFieldColors(),
                        )
                    }
                    SignInErrorText(error?.smbSignInMessage(provider))
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
                    SignInPrimaryButton(
                        text = stringResource(if (busy) Res.string.servers_connecting else Res.string.action_continue),
                        enabled = !busy && address.isNotBlank(),
                        loading = busy,
                        onClick = ::discover,
                    )
                    if (busy) {
                        SignInTextButton(
                            text = stringResource(Res.string.action_cancel),
                            enabled = true,
                            onClick = {
                                activeActionJob?.cancel()
                                activeActionJob = null
                                busy = false
                            },
                        )
                    }
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s8))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                    ) {
                        TextButton(
                            enabled = !busy && address.isNotBlank(),
                            modifier = Modifier.nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                            onClick = {
                                val exported = encodeSmbShareableConfig(
                                    SmbShareableConfig(
                                        address = address.trim(),
                                        displayName = displayName.trim(),
                                        username = username.trim(),
                                        domain = domain.trim(),
                                        autoAddToSaved = autoAddToSaved,
                                        folders = folders,
                                    ),
                                )
                                clipboardManager.setText(AnnotatedString(exported))
                                scope.launch {
                                    NuvioToastController.show(getString(Res.string.smb_config_copied))
                                }
                            },
                        ) {
                            Text(stringResource(Res.string.smb_export_config))
                        }
                        TextButton(
                            enabled = !busy,
                            modifier = Modifier.nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                            onClick = {
                                val clipText = clipboardManager.getText()?.text.orEmpty()
                                val imported = decodeSmbShareableConfig(clipText)
                                if (imported == null) {
                                    scope.launch {
                                        NuvioToastController.show(getString(Res.string.smb_config_invalid))
                                    }
                                } else {
                                    address = imported.address
                                    if (imported.displayName.isNotBlank()) {
                                        displayName = imported.displayName
                                        lastAutoDisplayName = null
                                    }
                                    if (imported.username.isNotBlank()) username = imported.username
                                    if (imported.password.isNotEmpty()) password = imported.password
                                    if (imported.domain.isNotBlank()) domain = imported.domain
                                    autoAddToSaved = imported.autoAddToSaved
                                    if (imported.folders.isNotEmpty()) folders = imported.folders
                                    error = null
                                    scope.launch {
                                        NuvioToastController.show(getString(Res.string.smb_config_imported))
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(Res.string.smb_import_config))
                        }
                    }
                }

                SmbSignInStep.FOLDERS -> {
                    val shareLabel = discoveredLocation?.canonicalUrl ?: address
                    val currentBrowsePath = browseStack.lastOrNull()
                    val visibleFolders = if (currentBrowsePath == null) folders else browseEntries
                    SheetHeader(
                        title = stringResource(Res.string.smb_folders_title),
                        subtitle = if (currentBrowsePath == null) {
                            stringResource(Res.string.smb_folders_subtitle, shareLabel)
                        } else {
                            smbBrowseSubtitle(shareLabel, currentBrowsePath)
                        },
                    )
                    if (busy) {
                        Spacer(modifier = Modifier.height(NuvioTokens.Space.s12))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = tokens.colors.accent,
                            trackColor = tokens.colors.surface,
                        )
                        if (showSlowWakeHint) {
                            Spacer(modifier = Modifier.height(NuvioTokens.Space.s6))
                            Text(
                                text = stringResource(Res.string.smb_waiting_disk_wakeup),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                    }
                    if (currentBrowsePath != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = NuvioTokens.Space.s8),
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    val previousStack = browseStack.dropLast(1)
                                    val parentPath = previousStack.lastOrNull()
                                    if (parentPath == null) {
                                        error = null
                                        browseStack = emptyList()
                                        browseEntries = emptyList()
                                    } else {
                                        browseSubfolders(parentPath, previousStack)
                                    }
                                },
                            ) {
                                Text(stringResource(Res.string.smb_browse_up))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
                    if (visibleFolders.isEmpty()) {
                        Text(
                            text = stringResource(Res.string.smb_browse_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.colors.textMuted,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12)) {
                            visibleFolders.forEachIndexed { index, folder ->
                                if (index > 0) {
                                    HorizontalDivider(color = tokens.colors.borderSubtle)
                                }
                                SmbFolderConfigRow(
                                    folder = folder,
                                    enabled = !busy,
                                    onToggle = { checked -> updateFolder(folder.copy(selected = checked)) },
                                    onKindChange = { kind -> updateFolder(folder.copy(kind = kind)) },
                                    onBrowseOnlyChange = { browseOnly -> updateFolder(folder.copy(browseOnly = browseOnly)) },
                                    onBrowse = if (folder.path.isNotEmpty() || currentBrowsePath == null) {
                                        { browseSubfolders(folder.path, browseStack + folder.path) }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
                    HorizontalDivider(color = tokens.colors.borderSubtle)
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s12))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = stringResource(Res.string.smb_auto_add_saved),
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.colors.textPrimary,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = stringResource(Res.string.smb_auto_add_saved_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                        Switch(
                            checked = autoAddToSaved,
                            enabled = !busy,
                            onCheckedChange = { autoAddToSaved = it },
                        )
                    }
                    SignInErrorText(error?.smbSignInMessage(provider))
                    Spacer(modifier = Modifier.height(NuvioTokens.Space.s20))
                    SignInPrimaryButton(
                        text = stringResource(if (busy) Res.string.smb_indexing else Res.string.smb_save_and_index),
                        enabled = !busy && folders.any { it.selected },
                        loading = busy,
                        onClick = ::saveAndConnect,
                    )
                    SignInTextButton(
                        text = stringResource(if (busy) Res.string.action_cancel else Res.string.action_back),
                        enabled = true,
                        onClick = {
                            if (busy) {
                                activeActionJob?.cancel()
                                activeActionJob = null
                                busy = false
                            } else {
                                error = null
                                browseStack = emptyList()
                                browseEntries = emptyList()
                                stepName = SmbSignInStep.CREDENTIALS.name
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SmbDetectedNetworkSection(
    servers: List<DiscoveredSmbServer>,
    scanning: Boolean,
    selectedHostLabel: String?,
    enabled: Boolean,
    onRescan: () -> Unit,
    onSelectServer: (DiscoveredSmbServer) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            ) {
                Text(
                    text = stringResource(Res.string.smb_detected_servers_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.Medium,
                )
                if (scanning) {
                    NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.sm))
                }
            }
            TextButton(enabled = enabled && !scanning, onClick = onRescan) {
                Text(stringResource(Res.string.smb_detected_rescan))
            }
        }

        if (servers.isEmpty()) {
            Text(
                text = stringResource(
                    if (scanning) Res.string.smb_detected_scanning else Res.string.smb_detected_none,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6)) {
                servers.forEach { server ->
                    val isSelected = selectedHostLabel == server.displayTitle
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(tokens.shapes.compactCard)
                            .nuvioFocusBorder(tokens.shapes.compactCard)
                            .clickable(enabled = enabled) { onSelectServer(server) },
                        shape = tokens.shapes.compactCard,
                        color = tokens.colors.surface,
                        border = if (isSelected) BorderStroke(1.dp, tokens.colors.accent) else null,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = NuvioTokens.Space.s12, vertical = NuvioTokens.Space.s10),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Dns,
                                contentDescription = null,
                                modifier = Modifier.size(tokens.icons.sm),
                                tint = if (isSelected) tokens.colors.accent else tokens.colors.textMuted,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = server.displayTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tokens.colors.textPrimary,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (SmbDiscoverySource.TAILSCALE in server.sources) {
                                    val routeSuffix = server.subnetRoutes
                                        .takeIf { it.isNotEmpty() }
                                        ?.joinToString(", ")
                                        ?.let { " · LAN $it" }
                                        .orEmpty()
                                    Text(
                                        text = "${stringResource(Res.string.tailscale_peer_badge)} · ${server.host}$routeSuffix",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else if (!server.displayTitle.equals(server.host, ignoreCase = true)) {
                                    Text(
                                        text = server.host,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmbDiscoveredSharesSection(
    selectedHostLabel: String?,
    loadingShares: Boolean,
    shares: List<SmbDiscoveredShare>,
    shareHint: SmbShareHint?,
    enabled: Boolean,
    onSelectShare: (SmbDiscoveredShare) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        if (loadingShares) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            ) {
                NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.sm))
                Text(
                    text = stringResource(Res.string.smb_detected_shares_loading, selectedHostLabel.orEmpty()),
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
            }
        } else if (shares.isNotEmpty()) {
            val hostLabel = selectedHostLabel.orEmpty()
            Text(
                text = stringResource(Res.string.smb_detected_shares_title, hostLabel),
                style = MaterialTheme.typography.labelLarge,
                color = tokens.colors.textPrimary,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusProperties { canFocus = false }
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            ) {
                shares.forEach { share ->
                    FilterChip(
                        selected = false,
                        enabled = enabled,
                        modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                        onClick = { onSelectShare(share) },
                        label = { Text(share.name, style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            labelColor = MaterialTheme.colorScheme.onSurface,
                        ),
                    )
                }
            }
        } else if (shareHint != null) {
            val hintText = when (shareHint) {
                SmbShareHint.AUTH_REQUIRED -> stringResource(
                    Res.string.smb_detected_shares_auth_hint,
                    selectedHostLabel.orEmpty(),
                )
                SmbShareHint.EMPTY -> stringResource(Res.string.smb_detected_shares_empty_hint)
            }
            Text(
                text = hintText,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmbFolderConfigRow(
    folder: SmbFolderConfig,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onKindChange: (ServerMediaKind) -> Unit,
    onBrowseOnlyChange: (Boolean) -> Unit,
    onBrowse: (() -> Unit)? = null,
) {
    val tokens = MaterialTheme.nuvio
    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        labelColor = MaterialTheme.colorScheme.onSurface,
        selectedContainerColor = tokens.colors.accent,
        selectedLabelColor = tokens.colors.onAccent,
        selectedLeadingIconColor = tokens.colors.onAccent,
    )
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = folder.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = folder.path.ifEmpty { stringResource(Res.string.smb_folder_root) },
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onBrowse != null) {
                TextButton(
                    enabled = enabled,
                    onClick = onBrowse,
                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                ) {
                    Text(stringResource(Res.string.smb_browse_subfolders), style = MaterialTheme.typography.labelMedium)
                }
            }
            Switch(
                checked = folder.selected,
                enabled = enabled,
                onCheckedChange = onToggle,
            )
        }
        if (folder.selected) {
            // Mode row: Indexed (Library) vs Browse only (Temporary / Unindexed) on its own FlowRow for narrow phones.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
            ) {
                FilterChip(
                    selected = !folder.browseOnly,
                    enabled = enabled,
                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                    onClick = { onBrowseOnlyChange(false) },
                    label = { Text(stringResource(Res.string.smb_folder_mode_indexed), style = MaterialTheme.typography.labelMedium) },
                    colors = chipColors,
                )
                FilterChip(
                    selected = folder.browseOnly,
                    enabled = enabled,
                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                    onClick = { onBrowseOnlyChange(true) },
                    label = { Text(stringResource(Res.string.smb_folder_mode_browse_only), style = MaterialTheme.typography.labelMedium) },
                    colors = chipColors,
                )
            }
            if (folder.browseOnly) {
                Text(
                    text = stringResource(Res.string.smb_folder_browse_only_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                    verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
                ) {
                    val options = listOf(
                        ServerMediaKind.MIXED to stringResource(Res.string.smb_content_mixed),
                        ServerMediaKind.MOVIE to stringResource(Res.string.smb_content_movies),
                        ServerMediaKind.SERIES to stringResource(Res.string.smb_content_series),
                    )
                    options.forEach { (kind, label) ->
                        FilterChip(
                            selected = folder.kind == kind,
                            enabled = enabled,
                            modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                            onClick = { onKindChange(kind) },
                            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                            colors = chipColors,
                        )
                    }
                }
            }
        }
    }
}

internal fun smbBrowseSubtitle(shareLabel: String, browsePath: String): String {
    val cleanShare = shareLabel.trimEnd('/')
    val cleanPath = runCatching { normalizeSmbRelativePath(browsePath) }.getOrElse { browsePath.trim('/') }
    return if (cleanPath.isEmpty()) cleanShare else "$cleanShare/$cleanPath"
}

internal fun applySmbFolderUpdate(
    folders: List<SmbFolderConfig>,
    updated: SmbFolderConfig,
): List<SmbFolderConfig> {
    val normalizedUpdated = updated.copy(path = normalizeSmbRelativePath(updated.path))
    val key = normalizedUpdated.path.lowercase()
    val normalizedFolders = folders.map { folder ->
        val normPath = normalizeSmbRelativePath(folder.path)
        if (normPath == folder.path) folder else folder.copy(path = normPath)
    }
    val existsInMain = normalizedFolders.any { it.path.lowercase() == key }
    val withUpdated = if (existsInMain) {
        normalizedFolders.map { if (it.path.lowercase() == key) normalizedUpdated else it }
    } else {
        normalizedFolders + normalizedUpdated
    }
    // Only de-overlap between two indexed (!browseOnly) folders; browse-only folders can coexist with an indexed parent/child.
    if (!normalizedUpdated.selected || normalizedUpdated.browseOnly) return withUpdated
    return withUpdated.map { folder ->
        if (folder.path.lowercase() == key || folder.browseOnly) {
            folder
        } else if (smbPathsOverlap(folder.path, normalizedUpdated.path)) {
            folder.copy(selected = false)
        } else {
            folder
        }
    }
}

@Composable
private fun ServerFailure.smbSignInMessage(provider: SmbProvider): String = when (this) {
    ServerFailure.AUTH_REQUIRED -> stringResource(Res.string.servers_error_auth)
    ServerFailure.NOT_FOUND -> stringResource(Res.string.smb_error_address)
    ServerFailure.UNREACHABLE -> stringResource(Res.string.servers_error_unreachable)
    ServerFailure.UNSUPPORTED -> stringResource(Res.string.servers_error_unsupported, provider.displayName, provider.minimumVersion)
    ServerFailure.FORBIDDEN -> stringResource(Res.string.servers_error_forbidden)
    else -> stringResource(Res.string.servers_error_failed)
}

@Serializable
internal data class SmbShareableConfig(
    val address: String,
    val displayName: String = "",
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val autoAddToSaved: Boolean = true,
    val folders: List<SmbFolderConfig> = emptyList(),
)

private val smbShareableJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

internal fun encodeSmbShareableConfig(config: SmbShareableConfig): String =
    smbShareableJson.encodeToString(config.copy(password = ""))

internal fun decodeSmbShareableConfig(raw: String): SmbShareableConfig? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("{")) {
        return runCatching { smbShareableJson.decodeFromString<SmbShareableConfig>(trimmed) }
            .getOrNull()
            ?.takeIf { it.address.isNotBlank() }
    }
    val parsedShare = runCatching { SmbLocation.parse(trimmed) }.getOrNull()
    if (parsedShare != null) {
        return SmbShareableConfig(
            address = parsedShare.location.canonicalUrl,
            username = parsedShare.embeddedUsername,
            password = parsedShare.embeddedPassword,
            domain = parsedShare.embeddedDomain,
        )
    }
    val parsedHost = SmbLocation.parseHostOnly(trimmed) ?: return null
    return SmbShareableConfig(
        address = parsedHost.baseAddress,
        username = parsedHost.embeddedUsername,
        password = parsedHost.embeddedPassword,
        domain = parsedHost.embeddedDomain,
    )
}
