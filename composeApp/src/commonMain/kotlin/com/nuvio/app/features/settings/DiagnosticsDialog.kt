package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.backup.BackupFileResult
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.diagnostics_clear
import nuvio.composeapp.generated.resources.diagnostics_cleared
import nuvio.composeapp.generated.resources.diagnostics_copied
import nuvio.composeapp.generated.resources.diagnostics_copy
import nuvio.composeapp.generated.resources.diagnostics_empty
import nuvio.composeapp.generated.resources.diagnostics_export
import nuvio.composeapp.generated.resources.diagnostics_export_failed
import nuvio.composeapp.generated.resources.diagnostics_exported
import nuvio.composeapp.generated.resources.diagnostics_last_crash_title
import nuvio.composeapp.generated.resources.diagnostics_recent_errors_title
import nuvio.composeapp.generated.resources.diagnostics_title
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticsLogDialog(
    onDismiss: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val lastCrash by AppDiagnostics.lastCrashReport.collectAsStateWithLifecycle()
    val recentErrors by AppDiagnostics.recentErrors.collectAsStateWithLifecycle()
    var exporting by remember { mutableStateOf(false) }

    DialogSurface(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.diagnostics_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .focusProperties { canFocus = false }
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        ) {
            if (lastCrash.isNullOrBlank() && recentErrors.isEmpty()) {
                Text(
                    text = stringResource(Res.string.diagnostics_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            } else {
                if (!lastCrash.isNullOrBlank()) {
                    Text(
                        text = stringResource(Res.string.diagnostics_last_crash_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.colors.danger,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = tokens.colors.surface,
                    ) {
                        Text(
                            text = lastCrash.orEmpty().trim(),
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = tokens.colors.textPrimary,
                        )
                    }
                }

                if (recentErrors.isNotEmpty()) {
                    Text(
                        text = stringResource(Res.string.diagnostics_recent_errors_title, recentErrors.size),
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.colors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
                        recentErrors.take(15).forEach { entry ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = tokens.colors.surface,
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "[${entry.tag}] ${entry.exceptionClass ?: if (entry.isCrash) "CRASH" else "ERROR"}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (entry.isCrash) tokens.colors.danger else tokens.colors.warning,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = entry.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.colors.textPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
        ) {
            DialogButton(
                text = stringResource(Res.string.diagnostics_copy),
                onClick = {
                    val report = AppDiagnostics.buildFullReport()
                    clipboardManager.setText(AnnotatedString(report))
                    scope.launch {
                        NuvioToastController.show(getString(Res.string.diagnostics_copied))
                    }
                },
            )
            DialogButton(
                text = stringResource(Res.string.diagnostics_export),
                enabled = !exporting,
                onClick = {
                    exporting = true
                    scope.launch {
                        try {
                            when (val res = AppDiagnostics.exportReportToFile()) {
                                is BackupFileResult.Success -> {
                                    NuvioToastController.show(
                                        getString(Res.string.diagnostics_exported, res.displayPath),
                                    )
                                }
                                is BackupFileResult.Error -> {
                                    NuvioToastController.show(
                                        getString(Res.string.diagnostics_export_failed, res.message),
                                    )
                                }
                                BackupFileResult.Cancelled -> Unit
                            }
                        } finally {
                            exporting = false
                        }
                    }
                },
            )
            if (!lastCrash.isNullOrBlank() || recentErrors.isNotEmpty()) {
                DialogButton(
                    text = stringResource(Res.string.diagnostics_clear),
                    style = DialogButtonStyle.Destructive,
                    onClick = {
                        AppDiagnostics.clearLogs()
                        scope.launch {
                            NuvioToastController.show(getString(Res.string.diagnostics_cleared))
                        }
                    },
                )
            }
            DialogButton(
                text = stringResource(Res.string.action_close),
                style = DialogButtonStyle.Primary,
                onClick = onDismiss,
            )
        }
    }
}
