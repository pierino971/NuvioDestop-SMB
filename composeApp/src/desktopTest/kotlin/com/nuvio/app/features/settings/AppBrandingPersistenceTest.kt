package com.nuvio.app.features.settings

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppBrandingPersistenceTest {

    @AfterTest
    fun tearDown() {
        AppBrandingStorage.initializeForDirectory(null)
        AppBrandingRepository.clearLoadedForTest()
    }

    @Test
    fun persistsCustomAppNameAndLogoModeAcrossReloadAndResetsCleanly() {
        val tempDir = Files.createTempDirectory("app-branding-test")
        try {
            AppBrandingStorage.initializeForDirectory(tempDir)
            AppBrandingRepository.clearLoadedForTest()
            AppBrandingRepository.ensureLoaded()
            assertEquals(DEFAULT_APP_BRAND_NAME, AppBrandingRepository.effectiveAppName())

            AppBrandingRepository.setCustomAppName("  TheaterBox  ")
            AppBrandingRepository.setLogoMode(AppBrandingLogoMode.TEXT_WORDMARK)
            assertEquals("TheaterBox", AppBrandingRepository.effectiveAppName())
            assertEquals(AppBrandingLogoMode.TEXT_WORDMARK, AppBrandingRepository.state.value.logoMode)

            // Simulate cold restart by clearing in-memory loaded state and reloading from tempDir
            AppBrandingRepository.clearLoadedForTest()
            AppBrandingRepository.ensureLoaded()
            assertEquals("TheaterBox", AppBrandingRepository.effectiveAppName())
            assertEquals(AppBrandingLogoMode.TEXT_WORDMARK, AppBrandingRepository.state.value.logoMode)

            // Reset to default restores Nuvio and clears disk custom settings
            AppBrandingRepository.resetToDefault()
            AppBrandingRepository.clearLoadedForTest()
            AppBrandingRepository.ensureLoaded()
            assertEquals(DEFAULT_APP_BRAND_NAME, AppBrandingRepository.effectiveAppName())
            assertNull(AppBrandingRepository.state.value.customAppName)
            assertEquals(AppBrandingLogoMode.AUTO, AppBrandingRepository.state.value.logoMode)
        } finally {
            AppBrandingStorage.initializeForDirectory(null)
            tempDir.toFile().deleteRecursively()
        }
    }
}
