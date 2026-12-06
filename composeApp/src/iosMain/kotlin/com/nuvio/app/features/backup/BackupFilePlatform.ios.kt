@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.UniformTypeIdentifiers.UTTypePlainText
import platform.darwin.NSObject
import kotlin.coroutines.resume

internal actual object BackupFilePlatform {
    actual val supportsSystemFilePicker: Boolean = true

    private var activeDelegate: NSObject? = null

    private fun backupDir(): String {
        val docs = (
            NSSearchPathForDirectoriesInDomains(
                NSDocumentDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String
            ) ?: "${NSHomeDirectory()}/Documents"
        return "$docs/NuvioBackups"
    }

    actual fun localBackupDirectoryPath(): String = backupDir()

    actual suspend fun listLocalBackups(): List<LocalBackupFileEntry> {
        val dir = backupDir()
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(dir)) return emptyList()
        val entries = fm.contentsOfDirectoryAtPath(dir, null) as? List<*> ?: return emptyList()
        return entries.mapNotNull { rawName ->
            val name = rawName as? String ?: return@mapNotNull null
            if (!name.endsWith(".json", ignoreCase = true)) return@mapNotNull null
            val fullPath = "$dir/$name"
            val attrs = fm.attributesOfItemAtPath(fullPath, null)
            val size = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
            val modEpoch = ((attrs?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970?.times(1000.0))?.toLong() ?: 0L
            LocalBackupFileEntry(
                name = name,
                path = fullPath,
                sizeBytes = size,
                lastModifiedEpochMs = modEpoch,
            )
        }.sortedByDescending { it.lastModifiedEpochMs }
    }

    actual suspend fun exportToLocalFolder(
        suggestedFileName: String,
        content: String,
    ): BackupFileResult {
        val fm = NSFileManager.defaultManager
        val dir = backupDir()
        fm.createDirectoryAtPath(dir, true, null, null)
        val safeName = suggestedFileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val fileName = if (safeName.endsWith(".json", ignoreCase = true)) safeName else "$safeName.json"
        val targetPath = "$dir/$fileName"
        val ok = NSString.create(string = content).writeToFile(
            targetPath,
            true,
            NSUTF8StringEncoding,
            null,
        )
        return if (ok) {
            BackupFileResult.Success(displayPath = targetPath)
        } else {
            BackupFileResult.Error("Unable to write backup file")
        }
    }

    actual suspend fun readLocalBackup(path: String): BackupFileResult {
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) {
            return BackupFileResult.Error("Backup file not found")
        }
        val text = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
            ?: return BackupFileResult.Error("Unable to read backup file")
        return BackupFileResult.Success(displayPath = path, content = text)
    }

    actual suspend fun exportWithFilePicker(
        suggestedFileName: String,
        content: String,
    ): BackupFileResult = withContext(Dispatchers.Main) {
        val presenter = topViewController() ?: return@withContext exportToLocalFolder(suggestedFileName, content)
        val tempPath = "${NSTemporaryDirectory()}$suggestedFileName"
        val written = NSString.create(string = content).writeToFile(tempPath, true, NSUTF8StringEncoding, null)
        if (!written) return@withContext BackupFileResult.Error("Unable to prepare backup file")
        val fileUrl = NSURL.fileURLWithPath(tempPath)

        suspendCancellableCoroutine<BackupFileResult> { cont ->
            val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
                override fun documentPicker(
                    controller: UIDocumentPickerViewController,
                    didPickDocumentsAtURLs: List<*>,
                ) {
                    activeDelegate = null
                    val pickedUrl = didPickDocumentsAtURLs.firstOrNull() as? NSURL
                    if (cont.isActive) {
                        cont.resume(BackupFileResult.Success(displayPath = pickedUrl?.lastPathComponent ?: suggestedFileName))
                    }
                }

                override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                    activeDelegate = null
                    if (cont.isActive) cont.resume(BackupFileResult.Cancelled)
                }
            }
            activeDelegate = delegate
            val picker = UIDocumentPickerViewController(forExportingURLs = listOf(fileUrl), asCopy = true)
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
        }
    }

    actual suspend fun importWithFilePicker(): BackupFileResult = withContext(Dispatchers.Main) {
        val presenter = topViewController()
            ?: return@withContext BackupFileResult.Error("Unable to present document picker")
        suspendCancellableCoroutine<BackupFileResult> { cont ->
            val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
                override fun documentPicker(
                    controller: UIDocumentPickerViewController,
                    didPickDocumentsAtURLs: List<*>,
                ) {
                    activeDelegate = null
                    val pickedUrl = didPickDocumentsAtURLs.firstOrNull() as? NSURL
                    if (pickedUrl == null) {
                        if (cont.isActive) cont.resume(BackupFileResult.Cancelled)
                        return
                    }
                    val accessed = pickedUrl.startAccessingSecurityScopedResource()
                    try {
                        val path = pickedUrl.path
                        val text = path?.let { NSString.stringWithContentsOfFile(it, NSUTF8StringEncoding, null) }
                        if (text != null) {
                            if (cont.isActive) {
                                cont.resume(BackupFileResult.Success(displayPath = pickedUrl.lastPathComponent ?: path, content = text))
                            }
                        } else if (cont.isActive) {
                            cont.resume(BackupFileResult.Error("Unable to read selected file"))
                        }
                    } finally {
                        if (accessed) pickedUrl.stopAccessingSecurityScopedResource()
                    }
                }

                override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                    activeDelegate = null
                    if (cont.isActive) cont.resume(BackupFileResult.Cancelled)
                }
            }
            activeDelegate = delegate
            val picker = UIDocumentPickerViewController(
                forOpeningContentTypes = listOf(UTTypeJSON, UTTypePlainText),
                asCopy = true,
            )
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
        }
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
