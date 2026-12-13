package com.nuvio.app.features.settings

import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Clock

internal object AppBrandingRepository {
    private const val MAX_LOGO_DOWNLOAD_BYTES = 8 * 1024 * 1024

    private val lock = SynchronizedObject()
    private val _state = MutableStateFlow(AppBrandingState())
    val state: StateFlow<AppBrandingState> = _state.asStateFlow()

    private var loaded = false

    fun ensureLoaded() {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val raw = runCatching { AppBrandingStorage.load() }.getOrDefault(AppBrandingState())
            val sanitizedLogoPath = raw.customLogoPath
                ?.takeIf { it.isNotBlank() && runCatching { AppBrandingStorage.customLogoExists(it) }.getOrDefault(false) }
            val sanitizedName = normalizeCustomAppName(raw.customAppName)
            val cleaned = raw.copy(
                customAppName = sanitizedName,
                customLogoPath = sanitizedLogoPath,
            )
            _state.value = cleaned
        }
    }

    fun effectiveAppName(): String {
        ensureLoaded()
        return _state.value.effectiveAppName
    }

    fun setCustomAppName(rawName: String?) {
        ensureLoaded()
        val normalized = normalizeCustomAppName(rawName)
        updateAndPersist { current ->
            current.copy(customAppName = normalized)
        }
    }

    fun setLogoMode(mode: AppBrandingLogoMode) {
        ensureLoaded()
        updateAndPersist { current ->
            current.copy(logoMode = mode)
        }
    }

    suspend fun importCustomLogoFromPicker(): AppBrandingLogoImportResult {
        ensureLoaded()
        val result = AppBrandingStorage.pickAndSaveCustomLogo()
        if (result is AppBrandingLogoImportResult.Success) {
            applyImportedLogoPath(result.savedPath)
        }
        return result
    }

    suspend fun importCustomLogoFromUrl(
        rawUrl: String,
        fetcher: suspend (url: String, maxBytes: Int) -> RawHttpResponse = { url, maxBytes ->
            httpRequestRaw(
                method = "GET",
                url = url,
                headers = mapOf("Accept" to "image/*"),
                body = "",
                followRedirects = true,
                maxResponseBodyBytes = maxBytes,
            )
        },
    ): AppBrandingLogoImportResult {
        ensureLoaded()
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return AppBrandingLogoImportResult.Error("Please enter a valid http:// or https:// image URL.")
        }
        val response = try {
            fetcher(trimmed, MAX_LOGO_DOWNLOAD_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            return AppBrandingLogoImportResult.Error(err.message ?: "Failed to download logo image.")
        }
        if (response.status !in 200..299) {
            return AppBrandingLogoImportResult.Error("Image server returned HTTP ${response.status}.")
        }
        if (response.body.endsWith("...[truncated]")) {
            return AppBrandingLogoImportResult.Error("Image file is too large (maximum 8 MB).")
        }
        val bytes = response.bodyBytes
        if (bytes.isEmpty()) {
            return AppBrandingLogoImportResult.Error("Downloaded image file was empty.")
        }
        val saved = AppBrandingStorage.saveCustomLogoBytes(bytes)
        if (saved is AppBrandingLogoImportResult.Success) {
            applyImportedLogoPath(saved.savedPath)
        }
        return saved
    }

    fun removeCustomLogo() {
        ensureLoaded()
        val oldPath = _state.value.customLogoPath
        runCatching { AppBrandingStorage.deleteCustomLogo(oldPath) }
        clearCustomBrandLogoCache()
        updateAndPersist { current ->
            current.copy(
                customLogoPath = null,
                logoMode = if (current.logoMode == AppBrandingLogoMode.CUSTOM_IMAGE) {
                    AppBrandingLogoMode.AUTO
                } else {
                    current.logoMode
                },
                logoVersion = nextLogoVersion(current.logoVersion),
            )
        }
    }

    fun resetToDefault() {
        ensureLoaded()
        val oldPath = _state.value.customLogoPath
        runCatching { AppBrandingStorage.deleteCustomLogo(oldPath) }
        clearCustomBrandLogoCache()
        synchronized(lock) {
            val next = AppBrandingState(logoVersion = nextLogoVersion(_state.value.logoVersion))
            _state.value = next
            runCatching { AppBrandingStorage.save(next) }
        }
    }

    internal fun resetForTest(state: AppBrandingState = AppBrandingState()) {
        synchronized(lock) {
            loaded = true
            _state.value = state
        }
    }

    internal fun clearLoadedForTest() {
        synchronized(lock) {
            loaded = false
            _state.value = AppBrandingState()
        }
    }

    private fun applyImportedLogoPath(path: String) {
        updateAndPersist { current ->
            current.copy(
                customLogoPath = path,
                logoMode = if (current.logoMode == AppBrandingLogoMode.DEFAULT_LOGO) {
                    AppBrandingLogoMode.AUTO
                } else {
                    current.logoMode
                },
                logoVersion = nextLogoVersion(current.logoVersion),
            )
        }
    }

    private fun updateAndPersist(transform: (AppBrandingState) -> AppBrandingState) {
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            runCatching { AppBrandingStorage.save(next) }
        }
    }

    private fun normalizeCustomAppName(raw: String?): String? {
        val cleaned = raw?.trim()?.replace(Regex("\\s+"), " ")?.take(MAX_CUSTOM_APP_NAME_LENGTH)
        return cleaned?.takeIf { it.isNotEmpty() && it != DEFAULT_APP_BRAND_NAME }
    }

    private fun nextLogoVersion(current: Long): Long {
        val now = Clock.System.now().toEpochMilliseconds()
        return if (now > current) now else current + 1L
    }
}
