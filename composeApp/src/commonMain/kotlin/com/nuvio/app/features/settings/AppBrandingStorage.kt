package com.nuvio.app.features.settings

internal sealed interface AppBrandingLogoImportResult {
    data class Success(val savedPath: String) : AppBrandingLogoImportResult
    data object Cancelled : AppBrandingLogoImportResult
    data class Error(val message: String) : AppBrandingLogoImportResult
}

internal expect object AppBrandingStorage {
    val supportsSystemImagePicker: Boolean
    fun load(): AppBrandingState
    fun save(state: AppBrandingState)
    fun customLogoExists(path: String): Boolean
    fun readCustomLogoBytes(path: String): ByteArray?
    fun deleteCustomLogo(path: String?)
    suspend fun saveCustomLogoBytes(rawBytes: ByteArray): AppBrandingLogoImportResult
    suspend fun pickAndSaveCustomLogo(): AppBrandingLogoImportResult
}
