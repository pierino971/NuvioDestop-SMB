package com.nuvio.app.features.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.cast_add_dlna_action
import nuvio.composeapp.generated.resources.cast_disconnect
import nuvio.composeapp.generated.resources.cast_empty_devices
import nuvio.composeapp.generated.resources.cast_manual_dlna_hint
import nuvio.composeapp.generated.resources.cast_picker_subtitle
import nuvio.composeapp.generated.resources.cast_picker_title
import nuvio.composeapp.generated.resources.cast_scanning
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CastDevicePickerSheet(
    visible: Boolean,
    mediaRequest: CastMediaRequest?,
    onDismiss: () -> Unit,
) {
    if (!visible || !isCastingUiAvailable()) return

    val sessionState by CastSessionManager.state.collectAsStateWithLifecycle()
    val tokens = MaterialTheme.nuvio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var manualHost by remember { mutableStateOf("") }
    var addingManual by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (visible) {
            CastSessionManager.startScanning()
        }
    }
    DisposableEffect(Unit) {
        onDispose { CastSessionManager.stopScanning() }
    }

    NuvioModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = if (sessionState.connectedDevice != null) Icons.Rounded.CastConnected else Icons.Rounded.Cast,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = stringResource(Res.string.cast_picker_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = tokens.colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(Res.string.cast_picker_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.colors.textMuted,
                        )
                    }
                }
                IconButton(
                    onClick = { CastSessionManager.startScanning() },
                    modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(12.dp), borderWidth = 2.dp),
                ) {
                    if (sessionState.isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            tint = tokens.colors.textPrimary,
                        )
                    }
                }
            }

            sessionState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            if (sessionState.devices.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (sessionState.isScanning) {
                            stringResource(Res.string.cast_scanning)
                        } else {
                            stringResource(Res.string.cast_empty_devices)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textMuted,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .focusProperties { canFocus = false },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(sessionState.devices, key = { it.id }) { device ->
                        val isConnected = sessionState.connectedDevice?.id == device.id
                        val shape = RoundedCornerShape(14.dp)
                        Surface(
                            shape = shape,
                            color = if (isConnected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                            } else {
                                tokens.colors.surfaceElevated
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .nuvioFocusBorder(shape, borderWidth = 2.dp)
                                .clickable(enabled = !sessionState.isConnecting && mediaRequest != null) {
                                    mediaRequest?.let { req ->
                                        CastSessionManager.castMedia(device, req)
                                        onDismiss()
                                    }
                                },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    imageVector = if (device.protocol == CastProtocol.Chromecast) Icons.Rounded.Cast else Icons.Rounded.Tv,
                                    contentDescription = null,
                                    tint = if (isConnected) MaterialTheme.colorScheme.primary else tokens.colors.textPrimary,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = device.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = tokens.colors.textPrimary,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = buildString {
                                            append(if (device.protocol == CastProtocol.Chromecast) "Chromecast" else "DLNA")
                                            device.modelName?.takeIf { it.isNotBlank() }?.let { append(" • ").append(it) }
                                            append(" • ").append(device.host)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isConnected) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = manualHost,
                    onValueChange = { manualHost = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(Res.string.cast_manual_dlna_hint)) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .nuvioFocusBorder(RoundedCornerShape(12.dp), borderWidth = 2.dp),
                )
                Button(
                    enabled = manualHost.isNotBlank() && !addingManual,
                    onClick = {
                        val target = manualHost.trim()
                        if (target.isEmpty()) return@Button
                        addingManual = true
                        scope.launch {
                            val resolved = CastSessionManager.addManualDlnaHost(target)
                            addingManual = false
                            if (resolved != null && mediaRequest != null) {
                                CastSessionManager.castMedia(resolved, mediaRequest)
                                onDismiss()
                            }
                        }
                    },
                    modifier = Modifier.nuvioFocusBorder(RoundedCornerShape(20.dp), borderWidth = 2.dp),
                ) {
                    Text(stringResource(Res.string.cast_add_dlna_action))
                }
            }

            if (sessionState.connectedDevice != null) {
                OutlinedButton(
                    onClick = {
                        CastSessionManager.stopCasting()
                        onDismiss()
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(RoundedCornerShape(20.dp), borderWidth = 2.dp),
                ) {
                    Text(stringResource(Res.string.cast_disconnect))
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}
