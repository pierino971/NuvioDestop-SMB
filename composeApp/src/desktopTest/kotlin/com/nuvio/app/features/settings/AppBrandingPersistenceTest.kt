package com.nuvio.app.features.settings

import com.nuvio.app.features.addons.RawHttpResponse
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun importsDownscalesValidatesAndRemovesCustomLogoFromUrl() = runBlocking {
        val tempDir = Files.createTempDirectory("app-branding-logo-test")
        try {
            AppBrandingStorage.initializeForDirectory(tempDir)
            AppBrandingRepository.clearLoadedForTest()
            AppBrandingRepository.ensureLoaded()

            // 1. Invalid URL rejected
            val badScheme = AppBrandingRepository.importCustomLogoFromUrl("ftp://example.com/logo.png")
            assertIs<AppBrandingLogoImportResult.Error>(badScheme)

            // 2. HTTP error rejected
            val notFound = AppBrandingRepository.importCustomLogoFromUrl("https://example.com/missing.png") { _, _ ->
                RawHttpResponse(
                    status = 404,
                    statusText = "Not Found",
                    url = "https://example.com/missing.png",
                    body = "",
                    headers = emptyMap(),
                )
            }
            assertIs<AppBrandingLogoImportResult.Error>(notFound)

            // 3. Truncated oversized response rejected instead of saving half-downloaded image
            val truncated = AppBrandingRepository.importCustomLogoFromUrl("https://example.com/huge.jpg") { _, _ ->
                RawHttpResponse(
                    status = 200,
                    statusText = "OK",
                    url = "https://example.com/huge.jpg",
                    body = "partial\n...[truncated]",
                    bodyBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte()),
                    headers = emptyMap(),
                )
            }
            assertIs<AppBrandingLogoImportResult.Error>(truncated)
            assertTrue("too large" in truncated.message.lowercase())

            // 4. Non-image bytes rejected
            val garbage = AppBrandingRepository.importCustomLogoFromUrl("https://example.com/not-image.png") { _, _ ->
                RawHttpResponse(
                    status = 200,
                    statusText = "OK",
                    url = "https://example.com/not-image.png",
                    body = "<html>not an image</html>",
                    bodyBytes = "<html>not an image</html>".encodeToByteArray(),
                    headers = emptyMap(),
                )
            }
            assertIs<AppBrandingLogoImportResult.Error>(garbage)

            // 5. Valid 800x400 PNG is imported, downscaled to <= 512px max dimension, persisted, and survives reload
            val sourceImg = BufferedImage(800, 400, BufferedImage.TYPE_INT_ARGB)
            val pngBytes = ByteArrayOutputStream().use { out ->
                assertTrue(ImageIO.write(sourceImg, "png", out))
                out.toByteArray()
            }
            val imported = AppBrandingRepository.importCustomLogoFromUrl("https://example.com/logo.png") { _, _ ->
                RawHttpResponse(
                    status = 200,
                    statusText = "OK",
                    url = "https://example.com/logo.png",
                    body = "",
                    bodyBytes = pngBytes,
                    headers = emptyMap(),
                )
            }
            val success = assertIs<AppBrandingLogoImportResult.Success>(imported)
            val savedFile = File(success.savedPath)
            assertTrue(savedFile.isFile)
            val savedBytes = assertNotNull(AppBrandingStorage.readCustomLogoBytes(success.savedPath))
            val decoded = assertNotNull(ImageIO.read(ByteArrayInputStream(savedBytes)))
            assertEquals(512, decoded.width)
            assertEquals(256, decoded.height)

            // Reload from disk preserves logo path
            AppBrandingRepository.clearLoadedForTest()
            AppBrandingRepository.ensureLoaded()
            assertEquals(success.savedPath, AppBrandingRepository.state.value.customLogoPath)
            assertTrue(AppBrandingRepository.state.value.hasCustomLogo)

            // Remove custom logo deletes file on disk and clears state
            AppBrandingRepository.removeCustomLogo()
            assertNull(AppBrandingRepository.state.value.customLogoPath)
            assertFalse(savedFile.exists())
        } finally {
            AppBrandingStorage.initializeForDirectory(null)
            tempDir.toFile().deleteRecursively()
        }
    }
}
