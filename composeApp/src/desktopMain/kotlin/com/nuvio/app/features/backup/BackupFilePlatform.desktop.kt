package com.nuvio.app.features.backup

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FilenameFilter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.resume

internal actual object BackupFilePlatform {
    actual val supportsSystemFilePicker: Boolean = true

    private val localDir: Path
        get() = DesktopStorage.rootDir.resolve("NuvioBackups")

    actual fun localBackupDirectoryPath(): String = localDir.toAbsolutePath().toString()

    actual suspend fun listLocalBackups(): List<LocalBackupFileEntry> = withContext(Dispatchers.IO) {
        val dir = localDir
        if (!Files.isDirectory(dir)) return@withContext emptyList()
        runCatching {
            Files.list(dir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json", ignoreCase = true) }
                    .map { path ->
                        LocalBackupFileEntry(
                            name = path.fileName.toString(),
                            path = path.toAbsolutePath().toString(),
                            sizeBytes = runCatching { Files.size(path) }.getOrDefault(0L),
                            lastModifiedEpochMs = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L),
                        )
                    }
                    .sorted(Comparator.comparingLong<LocalBackupFileEntry> { it.lastModifiedEpochMs }.reversed())
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    actual suspend fun exportToLocalFolder(
        suggestedFileName: String,
        content: String,
    ): BackupFileResult = withContext(Dispatchers.IO) {
        runCatching {
            val dir = localDir
            Files.createDirectories(dir)
            val safeName = suggestedFileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = dir.resolve(if (safeName.endsWith(".json", ignoreCase = true)) safeName else "$safeName.json")
            Files.writeString(target, content, Charsets.UTF_8)
            BackupFileResult.Success(displayPath = target.toAbsolutePath().toString())
        }.getOrElse { err ->
            BackupFileResult.Error(err.message ?: "Unable to write backup file")
        }
    }

    actual suspend fun readLocalBackup(path: String): BackupFileResult = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(path)
            if (!file.isFile) {
                BackupFileResult.Error("Backup file not found")
            } else {
                BackupFileResult.Success(
                    displayPath = file.absolutePath,
                    content = file.readText(Charsets.UTF_8),
                )
            }
        }.getOrElse { err ->
            BackupFileResult.Error(err.message ?: "Unable to read backup file")
        }
    }

    actual suspend fun exportWithFilePicker(
        suggestedFileName: String,
        content: String,
    ): BackupFileResult {
        val chosen = showFileDialog(mode = FileDialog.SAVE, title = "Export Nuvio Backup", defaultFile = suggestedFileName)
            ?: return BackupFileResult.Cancelled
        val finalFile = if (chosen.name.endsWith(".json", ignoreCase = true)) chosen else File(chosen.parentFile, "${chosen.name}.json")
        return withContext(Dispatchers.IO) {
            runCatching {
                finalFile.parentFile?.mkdirs()
                finalFile.writeText(content, Charsets.UTF_8)
                BackupFileResult.Success(displayPath = finalFile.absolutePath)
            }.getOrElse { err ->
                BackupFileResult.Error(err.message ?: "Unable to save backup file")
            }
        }
    }

    actual suspend fun importWithFilePicker(): BackupFileResult {
        val chosen = showFileDialog(mode = FileDialog.LOAD, title = "Import Nuvio Backup", defaultFile = null)
            ?: return BackupFileResult.Cancelled
        return readLocalBackup(chosen.absolutePath)
    }

    private suspend fun showFileDialog(
        mode: Int,
        title: String,
        defaultFile: String?,
    ): File? = suspendCancellableCoroutine { cont ->
        EventQueue.invokeLater {
            try {
                val dialog = FileDialog(null as Frame?, title, mode).apply {
                    if (defaultFile != null) file = defaultFile
                    filenameFilter = FilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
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
