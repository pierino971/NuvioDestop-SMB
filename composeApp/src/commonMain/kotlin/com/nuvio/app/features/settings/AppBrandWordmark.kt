package com.nuvio.app.features.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.appTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.getDrawableResourceBytes
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.rememberResourceEnvironment

@Composable
internal fun AppBrandWordmark(
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    icon: AppIconOption? = null,
) {
    if (icon != null) {
        DefaultAppBrandWordmarkImage(
            icon = icon,
            modifier = modifier,
            contentDescription = contentDescription,
        )
        return
    }

    val brandingState by remember {
        AppBrandingRepository.ensureLoaded()
        AppBrandingRepository.state
    }.collectAsStateWithLifecycle()

    val logoPath = brandingState.customLogoPath
    val logoKey = if (!logoPath.isNullOrBlank()) "$logoPath#${brandingState.logoVersion}" else null
    val customBitmap by produceState(
        initialValue = logoKey?.let(CustomBrandLogoCache::get),
        key1 = logoKey,
    ) {
        value = if (logoKey != null && logoPath != null) {
            CustomBrandLogoCache.load(logoKey, logoPath)
        } else {
            null
        }
    }

    val effectiveMode = resolveEffectiveWordmarkMode(
        state = brandingState,
        customLogoAvailable = customBitmap != null,
    )

    when (effectiveMode) {
        EffectiveBrandWordmarkMode.CUSTOM_IMAGE -> {
            val loaded = customBitmap
            if (loaded != null) {
                val painter = remember(loaded) { BitmapPainter(loaded) }
                Image(
                    painter = painter,
                    contentDescription = contentDescription ?: brandingState.effectiveAppName,
                    modifier = modifier,
                    contentScale = ContentScale.Fit,
                )
            } else {
                DefaultAppBrandWordmarkImage(
                    icon = null,
                    modifier = modifier,
                    contentDescription = contentDescription ?: brandingState.effectiveAppName,
                )
            }
        }

        EffectiveBrandWordmarkMode.TEXT_WORDMARK -> {
            CustomTextBrandWordmark(
                text = brandingState.effectiveAppName,
                modifier = modifier,
            )
        }

        EffectiveBrandWordmarkMode.DEFAULT_LOGO -> {
            DefaultAppBrandWordmarkImage(
                icon = null,
                modifier = modifier,
                contentDescription = contentDescription ?: brandingState.effectiveAppName,
            )
        }
    }
}

@Composable
private fun CustomTextBrandWordmark(
    text: String,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val fontSizeSp = if (maxHeight.value.isFinite() && maxHeight.value > 0f) {
            (maxHeight.value * 0.68f).coerceIn(18f, 44f)
        } else {
            28f
        }
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontSize = fontSizeSp.sp,
                    lineHeight = (fontSizeSp * 1.1f).sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.5).sp,
                ),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DefaultAppBrandWordmarkImage(
    icon: AppIconOption?,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val resource = rememberAppBrandWordmarkResource(icon)
    val environment = rememberResourceEnvironment()
    val bitmap by produceState(AppBrandWordmarkCache[resource], resource, environment) {
        if (value == null) value = AppBrandWordmarkCache.load(resource, environment)
    }
    val loaded = bitmap
    val painter = if (loaded != null) {
        remember(loaded) { BitmapPainter(loaded) }
    } else {
        painterResource(resource)
    }
    Image(
        painter = painter,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = ContentScale.Fit,
    )
}

@Composable
internal fun PreloadAppBrandWordmark() {
    val brandingState by remember {
        AppBrandingRepository.ensureLoaded()
        AppBrandingRepository.state
    }.collectAsStateWithLifecycle()
    val resource = rememberAppBrandWordmarkResource(icon = null)
    val environment = rememberResourceEnvironment()
    LaunchedEffect(resource, environment, brandingState.customLogoPath, brandingState.logoVersion) {
        val customPath = brandingState.customLogoPath
        if (!customPath.isNullOrBlank()) {
            CustomBrandLogoCache.load("$customPath#${brandingState.logoVersion}", customPath)
        } else {
            AppBrandWordmarkCache.load(resource, environment)
        }
    }
}

@Composable
private fun rememberAppBrandWordmarkResource(icon: AppIconOption?): DrawableResource {
    val state by remember {
        AppIconRepository.ensureLoaded()
        AppIconRepository.state
    }.collectAsStateWithLifecycle()
    return icon?.wordmarkResource ?: MaterialTheme.appTheme.wordmarkResource(state.selected)
}

private object CustomBrandLogoCache {
    private val cached = MutableStateFlow<Pair<String, ImageBitmap>?>(null)

    operator fun get(key: String): ImageBitmap? = cached.value?.takeIf { it.first == key }?.second

    suspend fun load(key: String, path: String): ImageBitmap? {
        get(key)?.let { return it }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                AppBrandingStorage.readCustomLogoBytes(path)?.decodeToImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            cached.value = key to decoded
        }
        return decoded
    }
}

private object AppBrandWordmarkCache {
    private val bitmaps = MutableStateFlow<Map<DrawableResource, ImageBitmap>>(emptyMap())

    operator fun get(resource: DrawableResource): ImageBitmap? = bitmaps.value[resource]

    suspend fun load(resource: DrawableResource, environment: ResourceEnvironment): ImageBitmap {
        get(resource)?.let { return it }
        val bitmap = withContext(Dispatchers.Default) {
            getDrawableResourceBytes(environment, resource).decodeToImageBitmap()
        }
        bitmaps.update { cached -> cached + (resource to bitmap) }
        return bitmap
    }
}
