package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.FolderShared
import androidx.compose.material.icons.rounded.ImportExport
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.plex.PlexProvider
import com.nuvio.app.features.servers.silo.SiloProvider
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.tailscale.TAILNET_PEER_PROVIDER_ID
import com.nuvio.app.features.servers.tailscale.TailnetPlatformService
import com.nuvio.app.features.servers.tailscale.TailscaleConnectionState
import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.backup_quick_link_description
import nuvio.composeapp.generated.resources.backup_quick_link_title
import nuvio.composeapp.generated.resources.emby_logo
import nuvio.composeapp.generated.resources.jellyfin_logo
import nuvio.composeapp.generated.resources.plex_add_description
import nuvio.composeapp.generated.resources.plex_logo
import nuvio.composeapp.generated.resources.servers_add_description
import nuvio.composeapp.generated.resources.servers_empty
import nuvio.composeapp.generated.resources.servers_section_add
import nuvio.composeapp.generated.resources.servers_section_connected
import nuvio.composeapp.generated.resources.silo_add_description
import nuvio.composeapp.generated.resources.silo_logo
import nuvio.composeapp.generated.resources.smb_add_description
import nuvio.composeapp.generated.resources.tailscale_connect
import nuvio.composeapp.generated.resources.tailscale_copy_login
import nuvio.composeapp.generated.resources.tailscale_description_connected
import nuvio.composeapp.generated.resources.tailscale_description_disconnected
import nuvio.composeapp.generated.resources.tailscale_description_needs_login
import nuvio.composeapp.generated.resources.tailscale_description_starting
import nuvio.composeapp.generated.resources.tailscale_description_unavailable
import nuvio.composeapp.generated.resources.tailscale_disconnect
import nuvio.composeapp.generated.resources.tailscale_login_copied
import nuvio.composeapp.generated.resources.tailscale_logout
import nuvio.composeapp.generated.resources.tailscale_logout_confirm_message
import nuvio.composeapp.generated.resources.tailscale_logout_confirm_title
import nuvio.composeapp.generated.resources.tailscale_open_login
import nuvio.composeapp.generated.resources.tailscale_section_title
import nuvio.composeapp.generated.resources.tailscale_title
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

internal fun LazyListScope.mediaServersSettingsContent(
    isTablet: Boolean,
    onServerClick: () -> Unit,
    onBackupTransferClick: (() -> Unit)? = null,
) {
    item {
        val uiState by remember {
            ServerRepository.ensureLoaded()
            ServerRepository.uiState
        }.collectAsStateWithLifecycle()
        val tailscaleState by TailscaleRepository.uiState.collectAsStateWithLifecycle()
        LaunchedEffect(tailscaleState.state) {
            if (tailscaleState.state == TailscaleConnectionState.CONNECTED) {
                TailnetPlatformService.refreshPeers()
            }
        }
        val scope = rememberCoroutineScope()
        val uriHandler = LocalUriHandler.current
        @Suppress("DEPRECATION")
        val clipboardManager = LocalClipboardManager.current
        var lastAutoOpenedAuthUrl by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(tailscaleState.state, tailscaleState.authUrl) {
            val url = tailscaleState.authUrl
            if (tailscaleState.state == TailscaleConnectionState.NEEDS_LOGIN &&
                !url.isNullOrBlank() &&
                url != lastAutoOpenedAuthUrl
            ) {
                lastAutoOpenedAuthUrl = url
                runCatching { uriHandler.openUri(url) }
            } else if (tailscaleState.state == TailscaleConnectionState.CONNECTED ||
                tailscaleState.state == TailscaleConnectionState.STOPPED
            ) {
                lastAutoOpenedAuthUrl = null
            }
        }
        var confirmTailscaleLogout by remember { mutableStateOf(false) }
        var signIn by remember { mutableStateOf<ServerSignInRequest?>(null) }
        fun open(connection: ServerConnection) {
            MediaServerSelection.connectionId = connection.id
            onServerClick()
        }

        SettingsSection(
            title = stringResource(Res.string.servers_section_connected),
            isTablet = isTablet,
        ) {
            SettingsGroup(isTablet = isTablet) {
                if (uiState.connections.isEmpty()) {
                    Text(
                        text = stringResource(Res.string.servers_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.nuvio.colors.textMuted,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                }
                uiState.connections.forEachIndexed { index, connection ->
                    if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                    SettingsNavigationRow(
                        title = connection.name,
                        description = connection.statusText(uiState.failures[connection.id]),
                        icon = when (connection.providerId) {
                            SmbProvider.ID -> Icons.Rounded.FolderShared
                            TAILNET_PEER_PROVIDER_ID -> Icons.Rounded.VpnLock
                            else -> Icons.Rounded.Dns
                        },
                        isTablet = isTablet,
                        onClick = { open(connection) },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
        SettingsSection(
            title = stringResource(Res.string.servers_section_add),
            isTablet = isTablet,
        ) {
            SettingsGroup(isTablet = isTablet) {
                ServerProviders.registered
                    .filter { it.supportsManualAdd }
                    .forEachIndexed { index, provider ->
                        if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = provider.displayName,
                            description = provider.addDescription(),
                            icon = if (provider.id == SmbProvider.ID) Icons.Rounded.FolderShared else Icons.Rounded.Add,
                            iconPainter = provider.logo(),
                            isTablet = isTablet,
                            onClick = { signIn = ServerSignInRequest(provider) },
                        )
                    }
            }
        }

        Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
        SettingsSection(
            title = stringResource(Res.string.tailscale_section_title),
            isTablet = isTablet,
        ) {
            SettingsGroup(isTablet = isTablet) {
                when (tailscaleState.state) {
                    TailscaleConnectionState.UNAVAILABLE -> {
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_title),
                            description = stringResource(Res.string.tailscale_description_unavailable),
                            icon = Icons.Rounded.VpnLock,
                            enabled = false,
                            isTablet = isTablet,
                            onClick = {},
                        )
                    }

                    TailscaleConnectionState.STOPPED,
                    TailscaleConnectionState.ERROR,
                    -> {
                        val errorWithDiagnostics = if (tailscaleState.state == TailscaleConnectionState.ERROR) {
                            val errText = tailscaleState.errorMessage?.takeIf { it.isNotBlank() }
                            val tailLog = tailscaleState.recentLogs.lastOrNull()?.takeIf { it.isNotBlank() }
                            listOfNotNull(errText, tailLog).distinct().joinToString(" · ").takeIf { it.isNotBlank() }
                        } else {
                            tailscaleState.errorMessage?.takeIf { it.isNotBlank() }
                        }
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_connect),
                            description = errorWithDiagnostics
                                ?: stringResource(Res.string.tailscale_description_disconnected),
                            icon = Icons.Rounded.VpnLock,
                            isTablet = isTablet,
                            onClick = {
                                scope.launch {
                                    val updated = TailscaleRepository.connect()
                                    updated.authUrl?.let { url ->
                                        lastAutoOpenedAuthUrl = url
                                        runCatching { uriHandler.openUri(url) }
                                    }
                                }
                            },
                        )
                    }

                    TailscaleConnectionState.STARTING -> {
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_title),
                            description = stringResource(Res.string.tailscale_description_starting),
                            icon = Icons.Rounded.VpnLock,
                            enabled = false,
                            isTablet = isTablet,
                            trailingContent = {
                                NuvioLoadingIndicator(modifier = Modifier.size(MaterialTheme.nuvio.icons.sm))
                            },
                            onClick = {},
                        )
                    }

                    TailscaleConnectionState.NEEDS_LOGIN -> {
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_open_login),
                            description = stringResource(Res.string.tailscale_description_needs_login),
                            icon = Icons.Rounded.OpenInBrowser,
                            enabled = tailscaleState.authUrl != null,
                            isTablet = isTablet,
                            onClick = {
                                tailscaleState.authUrl?.let { url ->
                                    runCatching { uriHandler.openUri(url) }
                                }
                            },
                        )
                        if (tailscaleState.authUrl != null) {
                            SettingsGroupDivider(isTablet = isTablet)
                            SettingsNavigationRow(
                                title = stringResource(Res.string.tailscale_copy_login),
                                description = null,
                                icon = Icons.Rounded.ContentCopy,
                                isTablet = isTablet,
                                onClick = {
                                    tailscaleState.authUrl?.let { url ->
                                        clipboardManager.setText(AnnotatedString(url))
                                        scope.launch {
                                            NuvioToastController.show(getString(Res.string.tailscale_login_copied))
                                        }
                                    }
                                },
                            )
                        }
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_disconnect),
                            description = null,
                            icon = Icons.Rounded.Close,
                            isTablet = isTablet,
                            onClick = { scope.launch { TailscaleRepository.disconnect() } },
                        )
                    }

                    TailscaleConnectionState.CONNECTED -> {
                        val identityLabel = listOfNotNull(
                            tailscaleState.tailnetName?.takeIf { it.isNotBlank() },
                            tailscaleState.selfIp?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ").ifBlank { "tailnet" }
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_disconnect),
                            description = stringResource(
                                Res.string.tailscale_description_connected,
                                identityLabel,
                                tailscaleState.onlinePeersCount,
                            ),
                            icon = Icons.Rounded.VpnLock,
                            isTablet = isTablet,
                            onClick = { scope.launch { TailscaleRepository.disconnect() } },
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = stringResource(Res.string.tailscale_logout),
                            description = null,
                            icon = Icons.AutoMirrored.Rounded.Logout,
                            isTablet = isTablet,
                            onClick = { confirmTailscaleLogout = true },
                        )
                    }
                }
            }
        }

        if (onBackupTransferClick != null) {
            Spacer(modifier = Modifier.height(NuvioTokens.Space.s16))
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = stringResource(Res.string.backup_quick_link_title),
                    description = stringResource(Res.string.backup_quick_link_description),
                    icon = Icons.Rounded.ImportExport,
                    isTablet = isTablet,
                    onClick = onBackupTransferClick,
                )
            }
        }

        NuvioStatusModal(
            title = stringResource(Res.string.tailscale_logout_confirm_title),
            message = brandedStringResource(Res.string.tailscale_logout_confirm_message),
            isVisible = confirmTailscaleLogout,
            destructive = true,
            confirmText = stringResource(Res.string.tailscale_logout),
            dismissText = stringResource(Res.string.action_cancel),
            onConfirm = {
                confirmTailscaleLogout = false
                scope.launch { TailscaleRepository.logout() }
            },
            onDismiss = { confirmTailscaleLogout = false },
        )

        signIn?.let { request ->
            key(request.provider.id, request.existingConnection?.id) {
                ServerSignInSheet(
                    request = request,
                    onConnected = { connection ->
                        signIn = null
                        open(connection)
                    },
                    onDismiss = { signIn = null },
                )
            }
        }
    }
}

@Composable
private fun ServerConnection.statusText(failure: ServerFailure?): String {
    val smbTargetDetail = if (providerId == SmbProvider.ID) {
        runCatching { SmbLocation.parse(address).location }.getOrNull()?.let { loc ->
            val target = if (loc.basePath.isNotEmpty()) "${loc.share}/${loc.basePath}" else loc.share
            val alreadyInName = name.contains(loc.share, ignoreCase = true) &&
                (loc.basePath.isEmpty() || name.contains(loc.basePath, ignoreCase = true))
            target.takeUnless { alreadyInName }
        }
    } else {
        null
    }
    return listOfNotNull(identity(), smbTargetDetail, status(failure)?.first).joinToString(" · ")
}

@Composable
private fun ServerProvider.logo(): Painter? = when (id) {
    "jellyfin" -> painterResource(Res.drawable.jellyfin_logo)
    "emby" -> painterResource(Res.drawable.emby_logo)
    PlexProvider.ID -> painterResource(Res.drawable.plex_logo)
    SiloProvider.ID -> painterResource(Res.drawable.silo_logo)
    else -> null
}

@Composable
private fun ServerProvider.addDescription(): String = when (id) {
    PlexProvider.ID -> stringResource(Res.string.plex_add_description)
    SiloProvider.ID -> stringResource(Res.string.silo_add_description)
    SmbProvider.ID -> stringResource(Res.string.smb_add_description)
    else -> stringResource(Res.string.servers_add_description, displayName)
}

