@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.nuvio.app.features.settings

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.darwin.NSObject
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.math.max

internal actual object AppBrandingStorage {
    private const val KEY_CUSTOM_NAME = "nuvio_branding_custom_app_name"
    private const val KEY_CUSTOM_LOGO_PATH = "nuvio_branding_custom_logo_path"
    private const val KEY_LOGO_MODE = "nuvio_branding_logo_mode"
    private const val KEY_LOGO_VERSION = "nuvio_branding_logo_version"
    private const val MAX_LOGO_DIMENSION_PX = 512.0

    private var activeDelegate: NSObject? = null

    actual val supportsSystemImagePicker: Boolean = true

    private fun brandingDir(): String {
        val docs = (
            NSSearchPathForDirectoriesInDomains(
                NSDocumentDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String
            ) ?: "${NSHomeDirectory()}/Documents"
        return "$docs/branding"
    }

    actual fun load(): AppBrandingState {
        val defaults = NSUserDefaults.standardUserDefaults
        val name = defaults.stringForKey(KEY_CUSTOM_NAME)?.takeIf { it.isNotBlank() }
        val logoPath = defaults.stringForKey(KEY_CUSTOM_LOGO_PATH)?.takeIf { it.isNotBlank() }
        val modeName = defaults.stringForKey(KEY_LOGO_MODE)
        val mode = runCatching { AppBrandingLogoMode.valueOf(modeName.orEmpty()) }
            .getOrDefault(AppBrandingLogoMode.AUTO)
        val version = defaults.integerForKey(KEY_LOGO_VERSION).toLong()
        return AppBrandingState(
            customAppName = name,
            customLogoPath = logoPath,
            logoMode = mode,
            logoVersion = version,
        )
    }

    actual fun save(state: AppBrandingState) {
        val defaults = NSUserDefaults.standardUserDefaults
        if (state.customAppName.isNullOrBlank()) {
            defaults.removeObjectForKey(KEY_CUSTOM_NAME)
        } else {
            defaults.setObject(state.customAppName, forKey = KEY_CUSTOM_NAME)
        }
        if (state.customLogoPath.isNullOrBlank()) {
            defaults.removeObjectForKey(KEY_CUSTOM_LOGO_PATH)
        } else {
            defaults.setObject(state.customLogoPath, forKey = KEY_CUSTOM_LOGO_PATH)
        }
        defaults.setObject(state.logoMode.name, forKey = KEY_LOGO_MODE)
        defaults.setInteger(state.logoVersion, forKey = KEY_LOGO_VERSION)
    }

    actual fun customLogoExists(path: String): Boolean =
        path.isNotBlank() && NSFileManager.defaultManager.fileExistsAtPath(path)

    actual fun readCustomLogoBytes(path: String): ByteArray? {
        if (path.isBlank() || !NSFileManager.defaultManager.fileExistsAtPath(path)) return null
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        return data.toByteArray()
    }

    actual fun deleteCustomLogo(path: String?) {
        val fm = NSFileManager.defaultManager
        if (!path.isNullOrBlank() && fm.fileExistsAtPath(path)) {
            fm.removeItemAtPath(path, null)
        }
        val defaultPath = "${brandingDir()}/custom_logo.png"
        if (fm.fileExistsAtPath(defaultPath)) {
            fm.removeItemAtPath(defaultPath, null)
        }
    }

    actual suspend fun saveCustomLogoBytes(rawBytes: ByteArray): AppBrandingLogoImportResult {
        val nsData = rawBytes.toNSData()
        val image = UIImage.imageWithData(nsData)
            ?: return AppBrandingLogoImportResult.Error("Selected file is not a valid image.")
        val (width, height) = image.size.useContents { width to height }
        val maxDim = max(width, height)
        val finalImage = if (maxDim > MAX_LOGO_DIMENSION_PX && maxDim > 0.0) {
            val scale = MAX_LOGO_DIMENSION_PX / maxDim
            val targetW = (width * scale).coerceAtLeast(1.0)
            val targetH = (height * scale).coerceAtLeast(1.0)
            UIGraphicsBeginImageContextWithOptions(CGSizeMake(targetW, targetH), false, 1.0)
            image.drawInRect(CGRectMake(0.0, 0.0, targetW, targetH))
            val resized = UIGraphicsGetImageFromCurrentImageContext()
            UIGraphicsEndImageContext()
            resized ?: image
        } else {
            image
        }
        val pngData = UIImagePNGRepresentation(finalImage)
            ?: return AppBrandingLogoImportResult.Error("Failed to encode logo PNG.")
        val dir = brandingDir()
        NSFileManager.defaultManager.createDirectoryAtPath(dir, true, null, null)
        val targetPath = "$dir/custom_logo.png"
        val ok = pngData.writeToFile(targetPath, atomically = true)
        return if (ok) {
            AppBrandingLogoImportResult.Success(targetPath)
        } else {
            AppBrandingLogoImportResult.Error("Failed to write logo file.")
        }
    }

    actual suspend fun pickAndSaveCustomLogo(): AppBrandingLogoImportResult = withContext(Dispatchers.Main) {
        val presenter = topViewController()
            ?: return@withContext AppBrandingLogoImportResult.Error("Unable to present image picker.")
        val rawBytes = suspendCancellableCoroutine<ByteArray?> { cont ->
            val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
                override fun documentPicker(
                    controller: UIDocumentPickerViewController,
                    didPickDocumentsAtURLs: List<*>,
                ) {
                    activeDelegate = null
                    val pickedUrl = didPickDocumentsAtURLs.firstOrNull() as? NSURL
                    if (pickedUrl == null) {
                        if (cont.isActive) cont.resume(null)
                        return
                    }
                    val accessed = pickedUrl.startAccessingSecurityScopedResource()
                    val data = try {
                        pickedUrl.path?.let { NSData.dataWithContentsOfFile(it)?.toByteArray() }
                    } finally {
                        if (accessed) pickedUrl.stopAccessingSecurityScopedResource()
                    }
                    if (cont.isActive) cont.resume(data)
                }

                override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                    activeDelegate = null
                    if (cont.isActive) cont.resume(null)
                }
            }
            activeDelegate = delegate
            val picker = UIDocumentPickerViewController(
                forOpeningContentTypes = listOf(UTTypeImage),
                asCopy = true,
            )
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
        } ?: return@withContext AppBrandingLogoImportResult.Cancelled
        saveCustomLogoBytes(rawBytes)
    }

    private fun ByteArray.toNSData(): NSData =
        if (isEmpty()) {
            NSData()
        } else {
            usePinned { pinned ->
                NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
            }
        }

    private fun NSData.toByteArray(): ByteArray {
        val len = length.toInt()
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        val src = bytes ?: return ByteArray(0)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), src, length)
        }
        return out
    }

    private fun topViewController(): UIViewController? {
        val scenes = UIApplication.sharedApplication.connectedScenes
        var root: UIViewController? = null
        for (scene in scenes) {
            val windowScene = scene as? UIWindowScene ?: continue
            val keyWindow = windowScene.windows.firstOrNull { (it as? UIWindow)?.isKeyWindow() == true } as? UIWindow
            if (keyWindow?.rootViewController != null) {
                root = keyWindow.rootViewController
                break
            }
        }
        var current = root
        while (current?.presentedViewController != null) {
            current = current.presentedViewController
        }
        return current
    }
}
