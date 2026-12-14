package com.nuvio.app.features.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.controller.PlatformVirtualKeyboard
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.settings_appearance_branding_import_url
import nuvio.composeapp.generated.resources.settings_appearance_branding_logo_imported
import nuvio.composeapp.generated.resources.settings_appearance_branding_logo_mode_label
import nuvio.composeapp.generated.resources.settings_appearance_branding_logo_removed
import nuvio.composeapp.generated.resources.settings_appearance_branding_mode_auto
import nuvio.composeapp.generated.resources.settings_appearance_branding_mode_default
import nuvio.composeapp.generated.resources.settings_appearance_branding_mode_image
import nuvio.composeapp.generated.resources.settings_appearance_branding_mode_text
import nuvio.composeapp.generated.resources.settings_appearance_branding_name_label
import nuvio.composeapp.generated.resources.settings_appearance_branding_name_placeholder
import nuvio.composeapp.generated.resources.settings_appearance_branding_os_note
import nuvio.composeapp.generated.resources.settings_appearance_branding_pick_image
import nuvio.composeapp.generated.resources.settings_appearance_branding_preview_label
import nuvio.composeapp.generated.resources.settings_appearance_branding_remove_image
import nuvio.composeapp.generated.resources.settings_appearance_branding_reset
import nuvio.composeapp.generated.resources.settings_appearance_branding_reset_toast
import nuvio.composeapp.generated.resources.settings_appearance_branding_save_name
import nuvio.composeapp.generated.resources.settings_appearance_branding_saved_toast
import nuvio.composeapp.generated.resources.settings_appearance_branding_sheet_subtitle
import nuvio.composeapp.generated.resources.settings_appearance_branding_title
import nuvio.composeapp.generated.resources.settings_appearance_branding_url_label
import nuvio.composeapp.generated.resources.settings_appearance_branding_url_placeholder
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AppBrandingSheet(
    onDismiss: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val state by remember {
        AppBrandingRepository.ensureLoaded()
        AppBrandingRepository.state
    }.collectAsStateWithLifecycle()

    var nameInput by remember(state.customAppName) {
        mutableStateOf(state.customAppName.orEmpty())
    }
    var imageUrlInput by remember { mutableStateOf("") }
    var busyImporting by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }

    fun applyName() {
        statusError = null
        AppBrandingRepository.setCustomAppName(nameInput)
        scope.launch {
            NuvioToastController.show(getString(Res.string.settings_appearance_branding_saved_toast))
        }
    }

    NuvioModalBottomSheet(
        onDismissRequest = {
            scope.launch {
                dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss)
            }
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
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s16),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4)) {
                Text(
                    text = stringResource(Res.string.settings_appearance_branding_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                )
                Text(
                    text = stringResource(Res.string.settings_appearance_branding_sheet_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            }

            // Live Starting Splash Preview
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = tokens.shapes.card,
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(1.dp, tokens.colors.borderSubtle),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.settings_appearance_branding_preview_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.colors.textMuted,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.7f)
                            .height(44.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppBrandWordmark(
                            contentDescription = state.effectiveAppName,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                        )
                    }
                    Text(
                        text = state.effectiveAppName,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.colors.textSecondary,
                    )
                }
            }

            // Custom App Name
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { next ->
                        if (next.length <= MAX_CUSTOM_APP_NAME_LENGTH) {
                            nameInput = next
                            statusError = null
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    singleLine = true,
                    label = { Text(stringResource(Res.string.settings_appearance_branding_name_label)) },
                    placeholder = { Text(stringResource(Res.string.settings_appearance_branding_name_placeholder)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        PlatformVirtualKeyboard.hide()
                        applyName()
                    }),
                    shape = tokens.shapes.button,
                )
                Button(
                    onClick = ::applyName,
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    shape = tokens.shapes.button,
                ) {
                    Text(stringResource(Res.string.settings_appearance_branding_save_name))
                }
            }

            HorizontalDivider(color = tokens.colors.borderSubtle)

            // Logo Mode Selector
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8)) {
                Text(
                    text = stringResource(Res.string.settings_appearance_branding_logo_mode_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = tokens.colors.textPrimary,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                    verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                ) {
                    val modes = listOf(
                        AppBrandingLogoMode.AUTO to Res.string.settings_appearance_branding_mode_auto,
                        AppBrandingLogoMode.TEXT_WORDMARK to Res.string.settings_appearance_branding_mode_text,
                        AppBrandingLogoMode.CUSTOM_IMAGE to Res.string.settings_appearance_branding_mode_image,
                        AppBrandingLogoMode.DEFAULT_LOGO to Res.string.settings_appearance_branding_mode_default,
                    )
                    modes.forEach { (mode, labelRes) ->
                        val selected = state.logoMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = {
                                statusError = null
                                AppBrandingRepository.setLogoMode(mode)
                            },
                            label = { Text(stringResource(labelRes)) },
                            modifier = Modifier.nuvioFocusBorder(tokens.shapes.chip, borderWidth = 2.dp),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = tokens.colors.accent.copy(alpha = 0.22f),
                                selectedLabelColor = tokens.colors.textPrimary,
                            ),
                        )
                    }
                }
            }

            // Custom Starting Logo Image Actions (File Picker + URL Import)
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                ) {
                    if (AppBrandingStorage.supportsSystemImagePicker) {
                        OutlinedButton(
                            enabled = !busyImporting,
                            onClick = {
                                statusError = null
                                busyImporting = true
                                scope.launch {
                                    try {
                                        when (val res = AppBrandingRepository.importCustomLogoFromPicker()) {
                                            is AppBrandingLogoImportResult.Success -> {
                                                NuvioToastController.show(
                                                    getString(Res.string.settings_appearance_branding_logo_imported),
                                                )
                                            }
                                            AppBrandingLogoImportResult.Cancelled -> Unit
                                            is AppBrandingLogoImportResult.Error -> {
                                                statusError = res.message
                                            }
                                        }
                                    } finally {
                                        busyImporting = false
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                            shape = tokens.shapes.button,
                        ) {
                            Text(stringResource(Res.string.settings_appearance_branding_pick_image))
                        }
                    }
                    if (state.hasCustomLogo) {
                        OutlinedButton(
                            enabled = !busyImporting,
                            onClick = {
                                statusError = null
                                AppBrandingRepository.removeCustomLogo()
                                scope.launch {
                                    NuvioToastController.show(
                                        getString(Res.string.settings_appearance_branding_logo_removed),
                                    )
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                            shape = tokens.shapes.button,
                        ) {
                            Text(stringResource(Res.string.settings_appearance_branding_remove_image))
                        }
                    }
                }

                fun submitImageUrl() {
                    if (busyImporting || imageUrlInput.isBlank()) return
                    statusError = null
                    busyImporting = true
                    val targetUrl = imageUrlInput
                    scope.launch {
                        try {
                            when (val res = AppBrandingRepository.importCustomLogoFromUrl(targetUrl)) {
                                is AppBrandingLogoImportResult.Success -> {
                                    imageUrlInput = ""
                                    NuvioToastController.show(
                                        getString(Res.string.settings_appearance_branding_logo_imported),
                                    )
                                }
                                AppBrandingLogoImportResult.Cancelled -> Unit
                                is AppBrandingLogoImportResult.Error -> {
                                    statusError = res.message
                                }
                            }
                        } finally {
                            busyImporting = false
                        }
                    }
                }

                OutlinedTextField(
                    value = imageUrlInput,
                    onValueChange = {
                        imageUrlInput = it
                        statusError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    enabled = !busyImporting,
                    singleLine = true,
                    label = { Text(stringResource(Res.string.settings_appearance_branding_url_label)) },
                    placeholder = { Text(stringResource(Res.string.settings_appearance_branding_url_placeholder)) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = {
                        PlatformVirtualKeyboard.hide()
                        submitImageUrl()
                    }),
                    shape = tokens.shapes.button,
                )
                OutlinedButton(
                    enabled = !busyImporting && imageUrlInput.isNotBlank(),
                    onClick = ::submitImageUrl,
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                    shape = tokens.shapes.button,
                ) {
                    if (busyImporting) {
                        NuvioLoadingIndicator(modifier = Modifier.size(18.dp))
                    } else {
                        Text(stringResource(Res.string.settings_appearance_branding_import_url))
                    }
                }

                statusError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // Honest OS note
            Text(
                text = stringResource(Res.string.settings_appearance_branding_os_note),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
            )

            // Reset to Default
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    enabled = !busyImporting && (state.hasCustomName || state.hasCustomLogo || state.logoMode != AppBrandingLogoMode.AUTO),
                    onClick = {
                        statusError = null
                        nameInput = ""
                        imageUrlInput = ""
                        AppBrandingRepository.resetToDefault()
                        scope.launch {
                            NuvioToastController.show(getString(Res.string.settings_appearance_branding_reset_toast))
                        }
                    },
                    modifier = Modifier.nuvioFocusBorder(tokens.shapes.button, borderWidth = 2.dp),
                ) {
                    Text(stringResource(Res.string.settings_appearance_branding_reset))
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}
