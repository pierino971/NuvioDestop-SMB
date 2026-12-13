package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.Serializable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal const val DEFAULT_APP_BRAND_NAME = "Nuvio"
internal const val MAX_CUSTOM_APP_NAME_LENGTH = 48

@Serializable
internal enum class AppBrandingLogoMode {
    AUTO,
    TEXT_WORDMARK,
    CUSTOM_IMAGE,
    DEFAULT_LOGO,
}

internal enum class EffectiveBrandWordmarkMode {
    CUSTOM_IMAGE,
    TEXT_WORDMARK,
    DEFAULT_LOGO,
}

@Serializable
internal data class AppBrandingState(
    val customAppName: String? = null,
    val customLogoPath: String? = null,
    val logoMode: AppBrandingLogoMode = AppBrandingLogoMode.AUTO,
    val logoVersion: Long = 0L,
) {
    val effectiveAppName: String
        get() = customAppName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_APP_BRAND_NAME

    val hasCustomName: Boolean
        get() = !customAppName.isNullOrBlank() &&
            !customAppName.trim().equals(DEFAULT_APP_BRAND_NAME, ignoreCase = false)

    val hasCustomLogo: Boolean
        get() = !customLogoPath.isNullOrBlank()
}

internal fun resolveEffectiveWordmarkMode(
    state: AppBrandingState,
    customLogoAvailable: Boolean = state.hasCustomLogo,
): EffectiveBrandWordmarkMode = when (state.logoMode) {
    AppBrandingLogoMode.DEFAULT_LOGO -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    AppBrandingLogoMode.TEXT_WORDMARK -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
    AppBrandingLogoMode.CUSTOM_IMAGE -> when {
        customLogoAvailable -> EffectiveBrandWordmarkMode.CUSTOM_IMAGE
        state.hasCustomName -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
        else -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    }
    AppBrandingLogoMode.AUTO -> when {
        customLogoAvailable -> EffectiveBrandWordmarkMode.CUSTOM_IMAGE
        state.hasCustomName -> EffectiveBrandWordmarkMode.TEXT_WORDMARK
        else -> EffectiveBrandWordmarkMode.DEFAULT_LOGO
    }
}

private val BRAND_WORD_BOUNDARY_REGEX = Regex("""\bNuvio\b""")

/**
 * Replaces every standalone word-boundary occurrence of `Nuvio` with [appName].
 * Technical identifiers such as `NuvioBackups`, `nuvio://`, or `NuvioDestop-SMB` are preserved.
 */
internal fun String.applyAppBranding(appName: String = AppBrandingRepository.effectiveAppName()): String {
    val trimmed = appName.trim()
    if (trimmed.isEmpty() || trimmed == DEFAULT_APP_BRAND_NAME) return this
    if ("Nuvio" !in this) return this
    return BRAND_WORD_BOUNDARY_REGEX.replace(this, Regex.escapeReplacement(trimmed))
}

@Composable
internal fun rememberAppDisplayName(): String {
    val state by remember {
        AppBrandingRepository.ensureLoaded()
        AppBrandingRepository.state
    }.collectAsStateWithLifecycle()
    return state.effectiveAppName
}

@Composable
internal fun brandedStringResource(resource: StringResource): String {
    val appName = rememberAppDisplayName()
    return stringResource(resource).applyAppBranding(appName)
}

@Composable
internal fun brandedStringResource(resource: StringResource, vararg formatArgs: Any): String {
    val appName = rememberAppDisplayName()
    return stringResource(resource, *formatArgs).applyAppBranding(appName)
}

internal suspend fun getBrandedString(resource: StringResource): String =
    getString(resource).applyAppBranding(AppBrandingRepository.effectiveAppName())

internal suspend fun getBrandedString(resource: StringResource, vararg formatArgs: Any): String =
    getString(resource, *formatArgs).applyAppBranding(AppBrandingRepository.effectiveAppName())
