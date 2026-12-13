package com.nuvio.app.features.settings

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilenameFilter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

internal actual object AppBrandingStorage {
    private const val MAX_LOGO_DIMENSION_PX = 512
    private const val MAX_LOGO_FILE_BYTES = 10L * 1024L * 1024L
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private var overrideRootDir: Path? = null
    private val rootDir: Path
        get() = overrideRootDir ?: DesktopStorage.rootDir

    internal fun initializeForDirectory(directory: Path?) {
        overrideRootDir = directory
    }

    private val settingsFile: Path
        get() = rootDir.resolve("app-branding.json")

    private val brandingDir: Path
        get() = rootDir.resolve("branding")

    actual val supportsSystemImagePicker: Boolean = true

    actual fun load(): AppBrandingState {
        val file = settingsFile
        if (!Files.isRegularFile(file)) return AppBrandingState()
        return runCatching {
            json.decodeFromString(AppBrandingState.serializer(), Files.readString(file, Charsets.UTF_8))
        }.getOrDefault(AppBrandingState())
    }

    actual fun save(state: AppBrandingState) {
        val file = settingsFile
        val temp = file.resolveSibling("${file.fileName}.tmp")
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(temp, json.encodeToString(state), Charsets.UTF_8)
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    actual fun customLogoExists(path: String): Boolean =
        path.isNotBlank() && runCatching { File(path).isFile }.getOrDefault(false)

    actual fun readCustomLogoBytes(path: String): ByteArray? =
        runCatching {
            val file = File(path)
            if (file.isFile) file.readBytes() else null
        }.getOrNull()

    actual fun deleteCustomLogo(path: String?) {
        runCatching {
            if (!path.isNullOrBlank()) File(path).delete()
            Files.deleteIfExists(brandingDir.resolve("custom_logo.png"))
        }
    }

    actual suspend fun saveCustomLogoBytes(rawBytes: ByteArray): AppBrandingLogoImportResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val decoded = ImageIO.read(ByteArrayInputStream(rawBytes))
                    ?: return@withContext AppBrandingLogoImportResult.Error("Selected file is not a supported image.")
                val maxDim = max(decoded.width, decoded.height)
                val targetImage = if (maxDim > MAX_LOGO_DIMENSION_PX) {
                    val ratio = MAX_LOGO_DIMENSION_PX.toFloat() / maxDim.toFloat()
                    val targetW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                    val targetH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                    BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_ARGB).also { scaled ->
                        val g2d = scaled.createGraphics()
                        try {
                            g2d.setRenderingHint(
                                RenderingHints.KEY_INTERPOLATION,
                                RenderingHints.VALUE_INTERPOLATION_BICUBIC,
                            )
                            g2d.setRenderingHint(
                                RenderingHints.KEY_RENDERING,
                                RenderingHints.VALUE_RENDER_QUALITY,
                            )
                            g2d.setRenderingHint(
                                RenderingHints.KEY_ANTIALIASING,
                                RenderingHints.VALUE_ANTIALIAS_ON,
                            )
                            g2d.drawImage(decoded, 0, 0, targetW, targetH, null)
                        } finally {
                            g2d.dispose()
                        }
                    }
                } else {
                    decoded
                }
                Files.createDirectories(brandingDir)
                val target = brandingDir.resolve("custom_logo.png")
                val temp = brandingDir.resolve("custom_logo.png.tmp")
                check(ImageIO.write(targetImage, "png", temp.toFile())) { "Failed to encode logo PNG." }
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                AppBrandingLogoImportResult.Success(target.toAbsolutePath().toString())
            }.getOrElse { err ->
                AppBrandingLogoImportResult.Error(err.message ?: "Failed to save custom logo.")
            }
        }

    actual suspend fun pickAndSaveCustomLogo(): AppBrandingLogoImportResult {
        val chosen = showImageFileDialog() ?: return AppBrandingLogoImportResult.Cancelled
        val fileSize = withContext(Dispatchers.IO) {
            runCatching { chosen.length() }.getOrDefault(-1L)
        }
        if (fileSize > MAX_LOGO_FILE_BYTES) {
            return AppBrandingLogoImportResult.Error("Selected image is too large (maximum 10 MB).")
        }
        val bytes = withContext(Dispatchers.IO) {
            runCatching { chosen.readBytes() }.getOrNull()
        } ?: return AppBrandingLogoImportResult.Error("Unable to read selected image file.")
        return saveCustomLogoBytes(bytes)
    }

    private suspend fun showImageFileDialog(): File? = suspendCancellableCoroutine { cont ->
        EventQueue.invokeLater {
            try {
                val owner = Frame.getFrames().firstOrNull { it.isShowing && it.isActive }
                    ?: Frame.getFrames().firstOrNull { it.isShowing }
                val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
                val dialog = FileDialog(owner, "Select Starting Logo Image", FileDialog.LOAD).apply {
                    if (isWindows) {
                        file = "*.png;*.jpg;*.jpeg;*.webp"
                    }
                    filenameFilter = FilenameFilter { _, name ->
                        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
                    }
                    isVisible = true
                }
                val dir = dialog.directory
                val file = dialog.file
                dialog.dispose()
                val selected = if (dir != null && file != null) File(dir, file) else null
                if (cont.isActive) cont.resume(selected)
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}
