package com.nuvio.app.features.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.i18n.localizedByteUnit
import com.nuvio.app.core.ui.NuvioSurfaceCard
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.features.backup.BackupExportOptions
import com.nuvio.app.features.backup.BackupFilePlatform
import com.nuvio.app.features.backup.BackupFileResult
import com.nuvio.app.features.backup.BackupImportMode
import com.nuvio.app.features.backup.LocalBackupFileEntry
import com.nuvio.app.features.backup.NuvioBackupCodec
import com.nuvio.app.features.backup.NuvioBackupPayload
import com.nuvio.app.features.backup.NuvioBackupService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.backup_action_confirm_import
import nuvio.composeapp.generated.resources.backup_action_export_file
import nuvio.composeapp.generated.resources.backup_action_export_local
import nuvio.composeapp.generated.resources.backup_action_import_file
import nuvio.composeapp.generated.resources.backup_action_refresh_local
import nuvio.composeapp.generated.resources.backup_export_description
import nuvio.composeapp.generated.resources.backup_export_failed
import nuvio.composeapp.generated.resources.backup_export_success
import nuvio.composeapp.generated.resources.backup_import_failed
import nuvio.composeapp.generated.resources.backup_import_success
import nuvio.composeapp.generated.resources.backup_include_addons
import nuvio.composeapp.generated.resources.backup_include_addons_description
import nuvio.composeapp.generated.resources.backup_include_credentials
import nuvio.composeapp.generated.resources.backup_include_credentials_description
import nuvio.composeapp.generated.resources.backup_include_favorites
import nuvio.composeapp.generated.resources.backup_include_favorites_description
import nuvio.composeapp.generated.resources.backup_include_library
import nuvio.composeapp.generated.resources.backup_include_library_description
import nuvio.composeapp.generated.resources.backup_include_servers
import nuvio.composeapp.generated.resources.backup_include_servers_description
import nuvio.composeapp.generated.resources.backup_invalid_file
import nuvio.composeapp.generated.resources.backup_local_empty
import nuvio.composeapp.generated.resources.backup_local_folder_label
import nuvio.composeapp.generated.resources.backup_mode_merge
import nuvio.composeapp.generated.resources.backup_mode_merge_description
import nuvio.composeapp.generated.resources.backup_mode_replace
import nuvio.composeapp.generated.resources.backup_mode_replace_description
import nuvio.composeapp.generated.resources.backup_nothing_selected
import nuvio.composeapp.generated.resources.backup_preview_credentials_note
import nuvio.composeapp.generated.resources.backup_preview_no_credentials_note
import nuvio.composeapp.generated.resources.backup_preview_summary
import nuvio.composeapp.generated.resources.backup_preview_title
import nuvio.composeapp.generated.resources.backup_section_export
import nuvio.composeapp.generated.resources.backup_section_import
import nuvio.composeapp.generated.resources.backup_section_local_files
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal fun LazyListScope.backupTransferSettingsContent(
    isTablet: Boolean,
) {
    item(key = "backup_transfer_body") {
        BackupTransferSettingsBody(isTablet = isTablet)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun BackupTransferSettingsBody(
    isTablet: Boolean,
) {
    val scope = rememberCoroutineScope()
    val tokens = MaterialTheme.nuvio
    val colorScheme = MaterialTheme.colorScheme
    val previewBringIntoViewRequester = remember { BringIntoViewRequester() }
    val previewConfirmFocusRequester = remember { FocusRequester() }

    var includeLibrary by rememberSaveable { mutableStateOf(true) }
    var includeFavorites by rememberSaveable { mutableStateOf(true) }
    var includeServers by rememberSaveable { mutableStateOf(true) }
    var includeCredentials by rememberSaveable { mutableStateOf(false) }
    var includeAddons by rememberSaveable { mutableStateOf(true) }

    var isBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var localBackups by remember { mutableStateOf<List<LocalBackupFileEntry>>(emptyList()) }
    var pendingImportSource by remember { mutableStateOf<String?>(null) }
    var pendingImportPayload by remember { mutableStateOf<NuvioBackupPayload?>(null) }
    var selectedImportMode by rememberSaveable { mutableStateOf(BackupImportMode.MERGE.name) }

    val importMode = remember(selectedImportMode) {
        runCatching { BackupImportMode.valueOf(selectedImportMode) }.getOrDefault(BackupImportMode.MERGE)
    }
    val localFolderPath = remember { BackupFilePlatform.localBackupDirectoryPath() }
    val supportsPicker = remember { BackupFilePlatform.supportsSystemFilePicker }

    fun refreshLocalBackups() {
        scope.launch {
            localBackups = BackupFilePlatform.listLocalBackups()
        }
    }

    LaunchedEffect(Unit) {
        localBackups = BackupFilePlatform.listLocalBackups()
    }

    LaunchedEffect(pendingImportPayload) {
        if (pendingImportPayload != null) {
            runCatching { previewBringIntoViewRequester.bringIntoView() }
            runCatching { previewConfirmFocusRequester.requestFocus() }
        }
    }

    fun currentExportOptions(): BackupExportOptions = BackupExportOptions(
        includeLibrary = includeLibrary,
        includeFavorites = includeFavorites,
        includeServers = includeServers,
        includeCredentials = includeServers && includeCredentials,
        includeAddons = includeAddons,
    )

    fun runExport(useFilePicker: Boolean) {
        if (isBusy) return
        val options = currentExportOptions()
        if (!options.hasSelection) {
            scope.launch {
                val msg = getString(Res.string.backup_nothing_selected)
                errorMessage = msg
                NuvioToastController.show(msg)
            }
            return
        }
        isBusy = true
        statusMessage = null
        errorMessage = null
        scope.launch {
            try {
                val encoded = withContext(Dispatchers.Default) {
                    val payload = NuvioBackupService.buildExportPayload(options)
                    NuvioBackupCodec.encode(payload)
                }
                val fileName = NuvioBackupService.suggestedFileName()
                val result = if (useFilePicker) {
                    BackupFilePlatform.exportWithFilePicker(fileName, encoded)
                } else {
                    BackupFilePlatform.exportToLocalFolder(fileName, encoded)
                }
                when (result) {
                    is BackupFileResult.Success -> {
                        val msg = getString(Res.string.backup_export_success, result.displayPath)
                        statusMessage = msg
                        NuvioToastController.show(msg)
                        localBackups = BackupFilePlatform.listLocalBackups()
                    }
                    BackupFileResult.Cancelled -> Unit
                    is BackupFileResult.Error -> {
                        val msg = getString(Res.string.backup_export_failed, result.message)
                        errorMessage = msg
                        NuvioToastController.show(msg)
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                com.nuvio.app.core.diagnostics.AppDiagnostics.recordError("BackupExport", "Export failed: ${err.message}", err)
                val msg = getString(
                    Res.string.backup_export_failed,
                    com.nuvio.app.core.diagnostics.AppDiagnostics.userMessageFor(err, "Unknown error"),
                )
                errorMessage = msg
                NuvioToastController.show(msg)
            } finally {
                isBusy = false
            }
        }
    }

    fun loadForPreview(loader: suspend () -> BackupFileResult) {
        if (isBusy) return
        isBusy = true
        statusMessage = null
        errorMessage = null
        scope.launch {
            try {
                when (val result = loader()) {
                    is BackupFileResult.Success -> {
                        val decoded = withContext(Dispatchers.Default) {
                            NuvioBackupCodec.decode(result.content)
                        }
                        if (decoded == null) {
                            val msg = getBrandedString(Res.string.backup_invalid_file)
                            errorMessage = msg
                            NuvioToastController.show(msg)
                        } else {
                            pendingImportSource = result.displayPath
                            pendingImportPayload = decoded
                            selectedImportMode = BackupImportMode.MERGE.name
                        }
                    }
                    BackupFileResult.Cancelled -> Unit
                    is BackupFileResult.Error -> {
                        val msg = getString(Res.string.backup_import_failed, result.message)
                        errorMessage = msg
                        NuvioToastController.show(msg)
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                com.nuvio.app.core.diagnostics.AppDiagnostics.recordError("BackupImport", "Import failed: ${err.message}", err)
                val msg = getString(
                    Res.string.backup_import_failed,
                    com.nuvio.app.core.diagnostics.AppDiagnostics.userMessageFor(err, "Unknown error"),
                )
                errorMessage = msg
                NuvioToastController.show(msg)
            } finally {
                isBusy = false
            }
        }
    }

    fun executePendingImport() {
        val payload = pendingImportPayload ?: return
        if (isBusy) return
        isBusy = true
        statusMessage = null
        errorMessage = null
        scope.launch {
            try {
                val summary = withContext(Dispatchers.Default) {
                    NuvioBackupService.applyImportPayload(payload = payload, mode = importMode)
                }
                pendingImportPayload = null
                pendingImportSource = null
                val msg = getString(
                    Res.string.backup_import_success,
                    summary.libraryImported,
                    summary.favoritesImported,
                    summary.serversImported,
                    summary.addonsImported,
                )
                statusMessage = msg
                NuvioToastController.show(msg)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                com.nuvio.app.core.diagnostics.AppDiagnostics.recordError("BackupImport", "Import failed: ${err.message}", err)
                val msg = getString(
                    Res.string.backup_import_failed,
                    com.nuvio.app.core.diagnostics.AppDiagnostics.userMessageFor(err, "Unknown error"),
                )
                errorMessage = msg
                NuvioToastController.show(msg)
            } finally {
                isBusy = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        statusMessage?.let { msg ->
            NuvioSurfaceCard {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        errorMessage?.let { err ->
            NuvioSurfaceCard {
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.error,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // Import preview card (TV-remote & desktop friendly inline confirmation panel)
        pendingImportPayload?.let { preview ->
            NuvioSurfaceCard(
                modifier = Modifier.bringIntoViewRequester(previewBringIntoViewRequester),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(Res.string.backup_preview_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = tokens.colors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    pendingImportSource?.takeIf { it.isNotBlank() }?.let { src ->
                        Text(
                            text = src,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.colors.textMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = stringResource(
                            Res.string.backup_preview_summary,
                            preview.libraryCount,
                            preview.favoritesCount,
                            preview.serversCount,
                            preview.addonsCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textPrimary,
                    )
                    if (preview.serversCount > 0) {
                        Text(
                            text = stringResource(
                                if (preview.includesCredentials) {
                                    Res.string.backup_preview_credentials_note
                                } else {
                                    Res.string.backup_preview_no_credentials_note
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.colors.textMuted,
                        )
                    }

                    BackupModeOptionRow(
                        title = stringResource(Res.string.backup_mode_merge),
                        description = stringResource(Res.string.backup_mode_merge_description),
                        selected = importMode == BackupImportMode.MERGE,
                        onClick = { selectedImportMode = BackupImportMode.MERGE.name },
                    )
                    BackupModeOptionRow(
                        title = stringResource(Res.string.backup_mode_replace),
                        description = stringResource(Res.string.backup_mode_replace_description),
                        selected = importMode == BackupImportMode.REPLACE,
                        onClick = { selectedImportMode = BackupImportMode.REPLACE.name },
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { executePendingImport() },
                            enabled = !isBusy,
                            modifier = Modifier
                                .focusRequester(previewConfirmFocusRequester)
                                .nuvioFocusBorder(RoundedCornerShape(20.dp)),
                        ) {
                            Text(stringResource(Res.string.backup_action_confirm_import))
                        }
                        OutlinedButton(
                            onClick = {
                                pendingImportPayload = null
                                pendingImportSource = null
                            },
                            enabled = !isBusy,
                            modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp)),
                        ) {
                            Text(stringResource(Res.string.action_cancel))
                        }
                    }
                }
            }
        }

        // Export section
        SettingsSection(
            title = stringResource(Res.string.backup_section_export),
            isTablet = isTablet,
        ) {
            NuvioSurfaceCard {
                Text(
                    text = stringResource(Res.string.backup_export_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            SettingsGroup(isTablet = isTablet) {
                SettingsSwitchRow(
                    title = stringResource(Res.string.backup_include_library),
                    description = stringResource(Res.string.backup_include_library_description),
                    checked = includeLibrary,
                    isTablet = isTablet,
                    onCheckedChange = { includeLibrary = it },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.backup_include_favorites),
                    description = stringResource(Res.string.backup_include_favorites_description),
                    checked = includeFavorites,
                    isTablet = isTablet,
                    onCheckedChange = { includeFavorites = it },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.backup_include_servers),
                    description = stringResource(Res.string.backup_include_servers_description),
                    checked = includeServers,
                    isTablet = isTablet,
                    onCheckedChange = {
                        includeServers = it
                        if (!it) includeCredentials = false
                    },
                )
                if (includeServers) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsSwitchRow(
                        title = stringResource(Res.string.backup_include_credentials),
                        description = stringResource(Res.string.backup_include_credentials_description),
                        checked = includeCredentials,
                        isTablet = isTablet,
                        onCheckedChange = { includeCredentials = it },
                    )
                }
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.backup_include_addons),
                    description = stringResource(Res.string.backup_include_addons_description),
                    checked = includeAddons,
                    isTablet = isTablet,
                    onCheckedChange = { includeAddons = it },
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { runExport(useFilePicker = false) },
                    enabled = !isBusy,
                    modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp)),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(stringResource(Res.string.backup_action_export_local))
                }
                if (supportsPicker) {
                    OutlinedButton(
                        onClick = { runExport(useFilePicker = true) },
                        enabled = !isBusy,
                        modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp)),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FileUpload,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(stringResource(Res.string.backup_action_export_file))
                    }
                }
            }
        }

        // Import section
        SettingsSection(
            title = stringResource(Res.string.backup_section_import),
            isTablet = isTablet,
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (supportsPicker) {
                    Button(
                        onClick = { loadForPreview { BackupFilePlatform.importWithFilePicker() } },
                        enabled = !isBusy,
                        modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp)),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FileDownload,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(stringResource(Res.string.backup_action_import_file))
                    }
                }
                OutlinedButton(
                    onClick = { refreshLocalBackups() },
                    enabled = !isBusy,
                    modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp)),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(stringResource(Res.string.backup_action_refresh_local))
                }
            }
        }

        // Local Backups folder picker (TV-remote friendly!)
        SettingsSection(
            title = stringResource(Res.string.backup_section_local_files),
            isTablet = isTablet,
        ) {
            Text(
                text = stringResource(Res.string.backup_local_folder_label, localFolderPath),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            SettingsGroup(isTablet = isTablet) {
                if (localBackups.isEmpty()) {
                    Text(
                        text = stringResource(Res.string.backup_local_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textMuted,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                } else {
                    localBackups.forEachIndexed { index, entry ->
                        if (index > 0) SettingsGroupDivider(isTablet = isTablet)
                        SettingsNavigationRow(
                            title = entry.name,
                            description = formatBackupBytes(entry.sizeBytes),
                            icon = Icons.Rounded.Description,
                            isTablet = isTablet,
                            onClick = {
                                loadForPreview { BackupFilePlatform.readLocalBackup(entry.path) }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupModeOptionRow(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) colorScheme.primaryContainer.copy(alpha = 0.25f) else colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) colorScheme.primary else colorScheme.outlineVariant,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun formatBackupBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 ${localizedByteUnit("B")}"
    val kib = 1024.0
    val mib = kib * 1024.0
    val value = bytes.toDouble()
    return when {
        value >= mib -> "${((value / mib) * 10.0).toInt() / 10.0} ${localizedByteUnit("MB")}"
        value >= kib -> "${((value / kib) * 10.0).toInt() / 10.0} ${localizedByteUnit("KB")}"
        else -> "$bytes ${localizedByteUnit("B")}"
    }
}
