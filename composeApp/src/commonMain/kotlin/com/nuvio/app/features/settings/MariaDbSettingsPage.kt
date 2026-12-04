package com.nuvio.app.features.settings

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.sync.mariadb.MariaDbConfig
import com.nuvio.app.core.sync.mariadb.MariaDbSyncRepository
import com.nuvio.app.core.sync.mariadb.MariaDbTlsMode
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioSurfaceCard
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_settings_page_mariadb
import nuvio.composeapp.generated.resources.settings_mariadb_database
import nuvio.composeapp.generated.resources.settings_mariadb_description
import nuvio.composeapp.generated.resources.settings_mariadb_enable
import nuvio.composeapp.generated.resources.settings_mariadb_enable_description
import nuvio.composeapp.generated.resources.settings_mariadb_host
import nuvio.composeapp.generated.resources.settings_mariadb_password
import nuvio.composeapp.generated.resources.settings_mariadb_port
import nuvio.composeapp.generated.resources.settings_mariadb_sync_now
import nuvio.composeapp.generated.resources.settings_mariadb_test_connection
import nuvio.composeapp.generated.resources.settings_mariadb_tls_mode
import nuvio.composeapp.generated.resources.settings_mariadb_unavailable
import nuvio.composeapp.generated.resources.settings_mariadb_use_tailscale
import nuvio.composeapp.generated.resources.settings_mariadb_use_tailscale_description
import nuvio.composeapp.generated.resources.settings_mariadb_username
import org.jetbrains.compose.resources.stringResource

internal fun LazyListScope.mariaDbSettingsContent(
    isTablet: Boolean,
) {
    item(key = "mariadb_settings_body") {
        MariaDbSettingsBody(isTablet = isTablet)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MariaDbSettingsBody(
    isTablet: Boolean,
) {
    LaunchedEffect(Unit) {
        MariaDbSyncRepository.initialize()
    }
    val uiState by MariaDbSyncRepository.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val tokens = MaterialTheme.nuvio
    val colorScheme = MaterialTheme.colorScheme

    var host by rememberSaveable(uiState.config.host) { mutableStateOf(uiState.config.host) }
    var portText by rememberSaveable(uiState.config.port) { mutableStateOf(uiState.config.port.toString()) }
    var database by rememberSaveable(uiState.config.database) { mutableStateOf(uiState.config.database) }
    var username by rememberSaveable(uiState.config.username) { mutableStateOf(uiState.config.username) }
    var password by rememberSaveable(uiState.config.password) { mutableStateOf(uiState.config.password) }
    var showPassword by rememberSaveable { mutableStateOf(false) }

    fun currentEditedConfig(enabledOverride: Boolean = uiState.config.enabled, tlsOverride: MariaDbTlsMode = uiState.config.tlsMode, tsOverride: Boolean = uiState.config.useTailscale): MariaDbConfig =
        MariaDbConfig(
            enabled = enabledOverride,
            host = host.trim(),
            port = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 3306,
            database = database.trim().ifBlank { "nuvio" },
            username = username.trim(),
            password = password,
            tlsMode = tlsOverride,
            useTailscale = tsOverride,
        )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!uiState.isSupported) {
            NuvioSurfaceCard {
                Text(
                    text = stringResource(Res.string.settings_mariadb_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            }
            return@Column
        }

        SettingsGroup(isTablet = isTablet) {
            SettingsSwitchRow(
                title = stringResource(Res.string.settings_mariadb_enable),
                description = stringResource(Res.string.settings_mariadb_enable_description),
                checked = uiState.config.enabled,
                isTablet = isTablet,
                onCheckedChange = { enabled ->
                    val updated = currentEditedConfig(enabledOverride = enabled)
                    MariaDbSyncRepository.saveConfig(updated)
                    if (enabled && updated.isConfigured) {
                        scope.launch { MariaDbSyncRepository.syncIfEnabled() }
                    }
                },
            )
            SettingsGroupDivider(isTablet = isTablet)
            SettingsSwitchRow(
                title = stringResource(Res.string.settings_mariadb_use_tailscale),
                description = stringResource(Res.string.settings_mariadb_use_tailscale_description),
                checked = uiState.config.useTailscale,
                isTablet = isTablet,
                onCheckedChange = { useTs ->
                    MariaDbSyncRepository.saveConfig(currentEditedConfig(tsOverride = useTs))
                },
            )
        }

        NuvioSurfaceCard {
            Text(
                text = stringResource(Res.string.compose_settings_page_mariadb),
                style = MaterialTheme.typography.titleMedium,
                color = tokens.colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(Res.string.settings_mariadb_description),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
            )
            Spacer(modifier = Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = {
                        host = it
                        MariaDbSyncRepository.saveConfig(currentEditedConfig())
                    },
                    label = { Text(stringResource(Res.string.settings_mariadb_host)) },
                    placeholder = { Text("192.168.1.10 or db.tailnet.ts.net") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { raw ->
                        val digits = raw.filter(Char::isDigit).take(5)
                        portText = digits
                        MariaDbSyncRepository.saveConfig(currentEditedConfig())
                    },
                    label = { Text(stringResource(Res.string.settings_mariadb_port)) },
                    placeholder = { Text("3306") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                )
                OutlinedTextField(
                    value = database,
                    onValueChange = {
                        database = it
                        MariaDbSyncRepository.saveConfig(currentEditedConfig())
                    },
                    label = { Text(stringResource(Res.string.settings_mariadb_database)) },
                    placeholder = { Text("nuvio") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = {
                        username = it
                        MariaDbSyncRepository.saveConfig(currentEditedConfig())
                    },
                    label = { Text(stringResource(Res.string.settings_mariadb_username)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        MariaDbSyncRepository.saveConfig(currentEditedConfig())
                    },
                    label = { Text(stringResource(Res.string.settings_mariadb_password)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null,
                                tint = tokens.colors.textMuted,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                )

                Text(
                    text = stringResource(Res.string.settings_mariadb_tls_mode),
                    style = MaterialTheme.typography.labelLarge,
                    color = tokens.colors.textMuted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MariaDbTlsMode.entries.forEach { mode ->
                        val selected = uiState.config.tlsMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = {
                                MariaDbSyncRepository.saveConfig(currentEditedConfig(tlsOverride = mode))
                            },
                            label = { Text(mode.label) },
                            modifier = Modifier.nuvioFocusBorder(tokens.shapes.compactCard, borderWidth = 2.dp),
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = colorScheme.surfaceContainerHigh,
                                labelColor = colorScheme.onSurface,
                                selectedContainerColor = colorScheme.primary,
                                selectedLabelColor = colorScheme.onPrimary,
                            ),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val cfg = currentEditedConfig()
                        MariaDbSyncRepository.saveConfig(cfg)
                        scope.launch { MariaDbSyncRepository.testConnection(cfg) }
                    },
                    enabled = !uiState.isTesting && !uiState.isSyncing,
                    modifier = Modifier
                        .weight(1f)
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = colorScheme.surfaceContainerHigh,
                        contentColor = colorScheme.onSurface,
                    ),
                ) {
                    if (uiState.isTesting) {
                        NuvioLoadingIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Text(stringResource(Res.string.settings_mariadb_test_connection))
                    }
                }

                Button(
                    onClick = {
                        val cfg = currentEditedConfig()
                        MariaDbSyncRepository.saveConfig(cfg)
                        scope.launch { MariaDbSyncRepository.syncNow() }
                    },
                    enabled = !uiState.isTesting && !uiState.isSyncing,
                    modifier = Modifier
                        .weight(1f)
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.primary,
                        contentColor = colorScheme.onPrimary,
                    ),
                ) {
                    if (uiState.isSyncing) {
                        NuvioLoadingIndicator(modifier = Modifier.size(16.dp))
                    } else {
                        Text(stringResource(Res.string.settings_mariadb_sync_now))
                    }
                }
            }

            uiState.statusMessage?.takeIf { it.isNotBlank() }?.let { status ->
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
            uiState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.danger,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }
}
