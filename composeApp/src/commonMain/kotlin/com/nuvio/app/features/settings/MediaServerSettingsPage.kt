package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.features.servers.ServerCapability
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.message
import com.nuvio.app.features.servers.serverFailure
import com.nuvio.app.features.servers.smb.SmbIndexPhase
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.supports
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.servers_catalog_metadata
import nuvio.composeapp.generated.resources.servers_catalog_metadata_description
import nuvio.composeapp.generated.resources.servers_enabled
import nuvio.composeapp.generated.resources.servers_enabled_description
import nuvio.composeapp.generated.resources.servers_import_watch_state
import nuvio.composeapp.generated.resources.servers_import_watch_state_description
import nuvio.composeapp.generated.resources.servers_libraries
import nuvio.composeapp.generated.resources.servers_libraries_description
import nuvio.composeapp.generated.resources.servers_no_libraries
import nuvio.composeapp.generated.resources.servers_refresh_libraries
import nuvio.composeapp.generated.resources.servers_remove
import nuvio.composeapp.generated.resources.servers_remove_confirm_message
import nuvio.composeapp.generated.resources.servers_remove_confirm_title
import nuvio.composeapp.generated.resources.servers_sign_in_again
import nuvio.composeapp.generated.resources.servers_signed_in_as
import nuvio.composeapp.generated.resources.servers_status_auth
import nuvio.composeapp.generated.resources.servers_status_disabled
import nuvio.composeapp.generated.resources.servers_status_unreachable
import nuvio.composeapp.generated.resources.smb_auto_add_saved
import nuvio.composeapp.generated.resources.smb_auto_add_saved_description
import nuvio.composeapp.generated.resources.smb_folder_browse_only_description
import nuvio.composeapp.generated.resources.smb_folder_mode_browse_only
import nuvio.composeapp.generated.resources.smb_folder_mode_indexed
import nuvio.composeapp.generated.resources.smb_index_empty
import nuvio.composeapp.generated.resources.smb_index_enriching
import nuvio.composeapp.generated.resources.smb_index_scanning
import nuvio.composeapp.generated.resources.smb_index_summary
import nuvio.composeapp.generated.resources.smb_force_refresh_artwork
import nuvio.composeapp.generated.resources.smb_force_refresh_artwork_description
import nuvio.composeapp.generated.resources.smb_reindex_description
import nuvio.composeapp.generated.resources.smb_reindex_disabled_browse_only
import nuvio.composeapp.generated.resources.smb_reindex_done
import nuvio.composeapp.generated.resources.smb_reindex_done_saved
import nuvio.composeapp.generated.resources.smb_reindex_library
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal object MediaServerSelection {
    var connectionId by mutableStateOf<String?>(null)
}

internal fun LazyListScope.mediaServerSettingsContent(
    isTablet: Boolean,
    onBack: () -> Unit,
) {
    item {
        val uiState by remember {
            ServerRepository.ensureLoaded()
            ServerRepository.uiState
        }.collectAsStateWithLifecycle()
        val connection = uiState.connections.firstOrNull { it.id == MediaServerSelection.connectionId }
        if (connection == null) {
            LaunchedEffect(Unit) { onBack() }
        } else {
            MediaServerSettingsBody(
                connection = connection,
                failure = uiState.failures[connection.id],
                isTablet = isTablet,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaServerSettingsBody(
    connection: ServerConnection,
    failure: ServerFailure?,
    isTablet: Boolean,
) {
    val tokens = MaterialTheme.nuvio
    val scope = rememberCoroutineScope()
    var refreshing by remember(connection.id) { mutableStateOf(false) }
    var reindexing by remember(connection.id) { mutableStateOf(false) }
    var signIn by remember { mutableStateOf<ServerSignInRequest?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    val rowPadding = if (isTablet) 20.dp else 16.dp
    val provider = ServerRepository.provider(connection)
    val smbProvider = provider as? SmbProvider
    val smbProgressMap by remember(smbProvider) {
        (smbProvider ?: SmbProvider.shared).progress
    }.collectAsStateWithLifecycle()
    val smbSummariesMap by remember(smbProvider) {
        (smbProvider ?: SmbProvider.shared).summaries
    }.collectAsStateWithLifecycle()
    val smbProgress = if (smbProvider != null) smbProgressMap[connection.id] else null
    val smbSummary = if (smbProvider != null) smbSummariesMap[connection.id] else null
    LaunchedEffect(connection.id, smbProvider) {
        if (smbProvider != null && smbSummariesMap[connection.id] == null) {
            withContext(Dispatchers.Default) {
                runCatching { smbProvider.indexSummary(connection.id) }
            }
        }
    }
    var autoAddToSaved by remember(connection.id, smbProvider) {
        mutableStateOf(smbProvider?.isAutoAddToSavedEnabled(connection.id) ?: true)
    }
    LaunchedEffect(connection.id, connection.libraries, connection.enabled, smbProvider) {
        if (smbProvider != null) {
            autoAddToSaved = smbProvider.isAutoAddToSavedEnabled(connection.id)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(tokens.spacing.listGap)) {
        SettingsGroup(isTablet = isTablet) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = rowPadding, vertical = if (isTablet) 16.dp else 14.dp),
                verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
            ) {
                Text(
                    text = connection.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = connection.identity(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textSecondary,
                )
                Text(
                    text = connection.address,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                connection.status(failure)?.let { (text, color) ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelLarge,
                        color = color,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (smbProvider != null) {
                    val indexText = when {
                        smbProgress != null && smbProgress.phase == SmbIndexPhase.SCANNING ->
                            stringResource(Res.string.smb_index_scanning, smbProgress.scannedDirs, smbProgress.foundVideos)
                        smbProgress != null && smbProgress.phase == SmbIndexPhase.ENRICHING ->
                            stringResource(Res.string.smb_index_enriching, smbProgress.enrichedItems, smbProgress.totalToEnrich)
                        smbSummary != null ->
                            stringResource(
                                Res.string.smb_index_summary,
                                smbSummary.movieCount,
                                smbSummary.seriesCount,
                                smbSummary.episodeCount,
                            )
                        else -> stringResource(Res.string.smb_index_empty)
                    }
                    Text(
                        text = indexText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (smbProgress != null) tokens.colors.accent else tokens.colors.textSecondary,
                    )
                    if (smbProgress != null) {
                        if (smbProgress.phase == SmbIndexPhase.ENRICHING && smbProgress.totalToEnrich > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    (smbProgress.enrichedItems.toFloat() / smbProgress.totalToEnrich.toFloat())
                                        .coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                color = tokens.colors.accent,
                                trackColor = tokens.colors.surface,
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                color = tokens.colors.accent,
                                trackColor = tokens.colors.surface,
                            )
                        }
                    }
                }
            }
        }

        SettingsGroup(isTablet = isTablet) {
            SettingsSwitchRow(
                title = stringResource(Res.string.servers_enabled),
                description = stringResource(Res.string.servers_enabled_description),
                checked = connection.enabled,
                isTablet = isTablet,
                onCheckedChange = { ServerRepository.setEnabled(connection.id, it) },
            )
            if (provider?.supports(ServerCapability.EXTERNAL_ID_LOOKUP) == true) {
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.servers_catalog_metadata),
                    description = stringResource(Res.string.servers_catalog_metadata_description, provider.displayName),
                    checked = connection.useCatalogMetadata,
                    enabled = connection.enabled,
                    isTablet = isTablet,
                    onCheckedChange = { ServerRepository.setCatalogMetadata(connection.id, it) },
                )
            }
            if (provider?.supports(ServerCapability.USER_STATE_READ) == true) {
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.servers_import_watch_state),
                    description = stringResource(Res.string.servers_import_watch_state_description, provider.displayName),
                    checked = connection.importWatchState,
                    enabled = connection.enabled,
                    isTablet = isTablet,
                    onCheckedChange = { ServerRepository.setImportWatchState(connection.id, it) },
                )
            }
            if (smbProvider != null) {
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.smb_auto_add_saved),
                    description = stringResource(Res.string.smb_auto_add_saved_description),
                    checked = autoAddToSaved,
                    enabled = connection.enabled && !reindexing && smbProgress == null,
                    isTablet = isTablet,
                    onCheckedChange = { checked ->
                        autoAddToSaved = checked
                        scope.launch {
                            runCatching { smbProvider.setAutoAddToSaved(connection.id, checked) }
                                .onFailure { if (it is CancellationException) throw it }
                                .onFailure {
                                    autoAddToSaved = smbProvider.isAutoAddToSavedEnabled(connection.id)
                                    NuvioToastController.show(getString(it.serverFailure().message()))
                                }
                        }
                    },
                )
            }
        }

        SettingsSection(
            title = stringResource(Res.string.servers_libraries),
            isTablet = isTablet,
        ) {
            Text(
                text = stringResource(
                    if (connection.libraries.isEmpty()) {
                        Res.string.servers_no_libraries
                    } else {
                        Res.string.servers_libraries_description
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
                modifier = Modifier.padding(bottom = NuvioTokens.Space.s10),
            )
            if (connection.libraries.isNotEmpty()) {
                val chipColors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    labelColor = MaterialTheme.colorScheme.onSurface,
                    selectedContainerColor = tokens.colors.accent,
                    selectedLabelColor = tokens.colors.onAccent,
                )
                SettingsGroup(isTablet = isTablet) {
                    connection.libraries.forEachIndexed { index, library ->
                        if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                        SettingsSwitchRow(
                            title = library.name,
                            description = if (smbProvider != null && library.selected && library.browseOnly) {
                                stringResource(Res.string.smb_folder_browse_only_description)
                            } else {
                                null
                            },
                            checked = library.selected,
                            enabled = connection.enabled,
                            isTablet = isTablet,
                            onCheckedChange = { ServerRepository.setLibrarySelected(connection.id, library.id, it) },
                        )
                        if (smbProvider != null && library.selected) {
                            FlowRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = rowPadding, end = rowPadding, bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                                verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
                            ) {
                                FilterChip(
                                    selected = !library.browseOnly,
                                    enabled = connection.enabled,
                                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                                    onClick = { ServerRepository.setLibraryBrowseOnly(connection.id, library.id, false) },
                                    label = {
                                        Text(
                                            stringResource(Res.string.smb_folder_mode_indexed),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    },
                                    colors = chipColors,
                                )
                                FilterChip(
                                    selected = library.browseOnly,
                                    enabled = connection.enabled,
                                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                                    onClick = { ServerRepository.setLibraryBrowseOnly(connection.id, library.id, true) },
                                    label = {
                                        Text(
                                            stringResource(Res.string.smb_folder_mode_browse_only),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    },
                                    colors = chipColors,
                                )
                            }
                        }
                    }
                }
            }
        }

        SettingsGroup(isTablet = isTablet) {
            if (smbProvider != null) {
                val isIndexingNow = reindexing || smbProgress != null
                val hasIndexedFolders = connection.selectedLibraries.isNotEmpty()
                SettingsNavigationRow(
                    title = stringResource(Res.string.smb_reindex_library),
                    description = stringResource(
                        if (hasIndexedFolders) {
                            Res.string.smb_reindex_description
                        } else {
                            Res.string.smb_reindex_disabled_browse_only
                        },
                    ),
                    icon = Icons.Rounded.Refresh,
                    enabled = connection.enabled && hasIndexedFolders && !isIndexingNow,
                    isTablet = isTablet,
                    trailingContent = if (isIndexingNow) {
                        { NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.sm)) }
                    } else {
                        null
                    },
                    onClick = {
                        reindexing = true
                        scope.launch {
                            try {
                                val summary = withContext(Dispatchers.Default) {
                                    smbProvider.reindex(connection.id)
                                }
                                val msg = if (autoAddToSaved) {
                                    getString(Res.string.smb_reindex_done_saved, summary.movieCount, summary.seriesCount)
                                } else {
                                    getString(Res.string.smb_reindex_done, summary.movieCount, summary.seriesCount)
                                }
                                NuvioToastController.show(msg)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Throwable) {
                                AppDiagnostics.recordError(
                                    "MediaServerSettings",
                                    "SMB reindex failed for ${connection.name}: ${err.message}",
                                    err,
                                )
                                NuvioToastController.show(
                                    AppDiagnostics.userMessageFor(err, getString(err.serverFailure().message())),
                                )
                            } finally {
                                reindexing = false
                            }
                        }
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.smb_force_refresh_artwork),
                    description = stringResource(Res.string.smb_force_refresh_artwork_description),
                    icon = Icons.Rounded.Sync,
                    enabled = connection.enabled && hasIndexedFolders && !isIndexingNow,
                    isTablet = isTablet,
                    trailingContent = if (isIndexingNow) {
                        { NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.sm)) }
                    } else {
                        null
                    },
                    onClick = {
                        reindexing = true
                        scope.launch {
                            try {
                                val summary = withContext(Dispatchers.Default) {
                                    smbProvider.reindex(
                                        connectionId = connection.id,
                                        forceRebuildMetadata = true,
                                        retryMissingMetadata = true,
                                    )
                                }
                                val msg = if (autoAddToSaved) {
                                    getString(Res.string.smb_reindex_done_saved, summary.movieCount, summary.seriesCount)
                                } else {
                                    getString(Res.string.smb_reindex_done, summary.movieCount, summary.seriesCount)
                                }
                                NuvioToastController.show(msg)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Throwable) {
                                AppDiagnostics.recordError(
                                    "MediaServerSettings",
                                    "SMB force artwork refresh failed for ${connection.name}: ${err.message}",
                                    err,
                                )
                                NuvioToastController.show(
                                    AppDiagnostics.userMessageFor(err, getString(err.serverFailure().message())),
                                )
                            } finally {
                                reindexing = false
                            }
                        }
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
            }
            SettingsNavigationRow(
                title = stringResource(Res.string.servers_refresh_libraries),
                description = null,
                icon = Icons.Rounded.Sync,
                enabled = connection.enabled && !refreshing,
                isTablet = isTablet,
                trailingContent = if (refreshing) {
                    { NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.sm)) }
                } else {
                    null
                },
                onClick = {
                    refreshing = true
                    scope.launch {
                        runCatching { ServerRepository.refreshLibraries(connection.id) }
                            .onFailure { if (it is CancellationException) throw it }
                            .onFailure { NuvioToastController.show(getString(it.serverFailure().message())) }
                        refreshing = false
                    }
                },
            )
            if (provider?.supportsManualAdd != false) {
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.servers_sign_in_again),
                    description = null,
                    icon = Icons.Rounded.Lock,
                    isTablet = isTablet,
                    onClick = {
                        signIn = provider?.let {
                            ServerSignInRequest(
                                provider = it,
                                address = connection.address,
                                username = connection.userName,
                                existingConnection = connection,
                            )
                        }
                    },
                )
            }
        }

        Button(
            onClick = { confirmRemove = true },
            modifier = Modifier
                .fillMaxWidth()
                .height(NuvioTokens.Space.s48 + NuvioTokens.Space.s4),
            shape = tokens.shapes.button,
            colors = ButtonDefaults.buttonColors(
                containerColor = tokens.colors.danger,
                contentColor = tokens.colors.textInverse,
            ),
        ) {
            Text(
                text = stringResource(Res.string.servers_remove),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }

    NuvioStatusModal(
        title = stringResource(Res.string.servers_remove_confirm_title),
        message = stringResource(Res.string.servers_remove_confirm_message, connection.name),
        isVisible = confirmRemove,
        confirmText = stringResource(Res.string.servers_remove),
        dismissText = stringResource(Res.string.action_cancel),
        onConfirm = {
            confirmRemove = false
            ServerRepository.remove(connection.id)
        },
        onDismiss = { confirmRemove = false },
    )

    signIn?.let { request ->
        key(request.provider.id, request.existingConnection?.id) {
            ServerSignInSheet(
                request = request,
                onConnected = { connected ->
                    signIn = null
                    MediaServerSelection.connectionId = connected.id
                },
                onDismiss = { signIn = null },
            )
        }
    }
}

@Composable
internal fun ServerConnection.identity(): String = stringResource(
    Res.string.servers_signed_in_as,
    ServerRepository.provider(this)?.displayName ?: providerId,
    userName,
)

@Composable
internal fun ServerConnection.status(failure: ServerFailure?): Pair<String, Color>? {
    val colors = MaterialTheme.nuvio.colors
    return when {
        !enabled -> stringResource(Res.string.servers_status_disabled) to colors.textMuted
        failure == ServerFailure.AUTH_REQUIRED -> stringResource(Res.string.servers_status_auth) to colors.danger
        failure == ServerFailure.UNREACHABLE -> stringResource(Res.string.servers_status_unreachable) to colors.warning
        else -> null
    }
}
