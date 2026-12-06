package com.nuvio.app.features.backup

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

internal actual object BackupFilePlatform {
    private var appContext: Context? = null
    private var activityRef: WeakReference<AppCompatActivity>? = null
    private var createDocumentLauncher: ActivityResultLauncher<Intent>? = null
    private var openDocumentLauncher: ActivityResultLauncher<Intent>? = null

    private sealed interface PickerOutcome {
        data class Picked(val uri: Uri) : PickerOutcome
        data object Cancelled : PickerOutcome
        data object LaunchFailed : PickerOutcome
    }

    private val pendingLock = Any()
    private var pendingCreateContinuation: CancellableContinuation<PickerOutcome>? = null
    private var pendingOpenContinuation: CancellableContinuation<PickerOutcome>? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun bindActivity(activity: AppCompatActivity) {
        appContext = activity.applicationContext
        activityRef = WeakReference(activity)
        createDocumentLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            val outcome = if (uri != null) PickerOutcome.Picked(uri) else PickerOutcome.Cancelled
            val cont = synchronized(pendingLock) {
                pendingCreateContinuation.also { pendingCreateContinuation = null }
            }
            if (cont != null && cont.isActive) cont.resume(outcome)
        }
        openDocumentLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            val outcome = if (uri != null) PickerOutcome.Picked(uri) else PickerOutcome.Cancelled
            val cont = synchronized(pendingLock) {
                pendingOpenContinuation.also { pendingOpenContinuation = null }
            }
            if (cont != null && cont.isActive) cont.resume(outcome)
        }
    }

    fun unbindActivity(activity: AppCompatActivity) {
        if (activityRef?.get() === activity) {
            activityRef = null
            createDocumentLauncher = null
            openDocumentLauncher = null
        }
    }

    actual val supportsSystemFilePicker: Boolean
        get() {
            val ctx = appContext ?: return false
            val probe = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
            }
            return runCatching { probe.resolveActivity(ctx.packageManager) != null }.getOrDefault(false)
        }

    private fun resolveLocalDir(): File {
        val ctx = appContext
        val base = ctx?.getExternalFilesDir(null) ?: ctx?.filesDir ?: File(".")
        return File(base, "NuvioBackups")
    }

    actual fun localBackupDirectoryPath(): String = resolveLocalDir().absolutePath

    actual suspend fun listLocalBackups(): List<LocalBackupFileEntry> = withContext(Dispatchers.IO) {
        val dir = resolveLocalDir()
        if (!dir.isDirectory) return@withContext emptyList()
        dir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
            .map { file ->
                LocalBackupFileEntry(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                    lastModifiedEpochMs = file.lastModified(),
                )
            }
    }

    actual suspend fun exportToLocalFolder(
        suggestedFileName: String,
        content: String,
    ): BackupFileResult = withContext(Dispatchers.IO) {
        runCatching {
            val dir = resolveLocalDir()
            if (!dir.exists()) dir.mkdirs()
            val safeName = suggestedFileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val fileName = if (safeName.endsWith(".json", ignoreCase = true)) safeName else "$safeName.json"
            val target = File(dir, fileName)
            val temp = File(dir, "$fileName.tmp")
            temp.writeText(content, Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            BackupFileResult.Success(displayPath = target.absolutePath)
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
        val ctx = appContext ?: return exportToLocalFolder(suggestedFileName, content)
        val launcher = createDocumentLauncher ?: return exportToLocalFolder(suggestedFileName, content)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, suggestedFileName)
        }
        val hasHandler = runCatching { intent.resolveActivity(ctx.packageManager) != null }.getOrDefault(false)
        if (!hasHandler) {
            return exportToLocalFolder(suggestedFileName, content)
        }
        val outcome = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<PickerOutcome> { cont ->
                synchronized(pendingLock) {
                    pendingCreateContinuation?.cancel()
                    pendingCreateContinuation = cont
                }
                cont.invokeOnCancellation {
                    synchronized(pendingLock) {
                        if (pendingCreateContinuation === cont) pendingCreateContinuation = null
                    }
                }
                try {
                    launcher.launch(intent)
                } catch (_: Throwable) {
                    synchronized(pendingLock) {
                        if (pendingCreateContinuation === cont) pendingCreateContinuation = null
                    }
                    if (cont.isActive) cont.resume(PickerOutcome.LaunchFailed)
                }
            }
        }
        val uri = when (outcome) {
            is PickerOutcome.Picked -> outcome.uri
            PickerOutcome.Cancelled -> return BackupFileResult.Cancelled
            PickerOutcome.LaunchFailed -> return exportToLocalFolder(suggestedFileName, content)
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: error("Unable to open selected document for writing")
                BackupFileResult.Success(displayPath = uri.lastPathSegment ?: uri.toString())
            }.getOrElse { err ->
                BackupFileResult.Error(err.message ?: "Unable to save backup file")
            }
        }
    }

    actual suspend fun importWithFilePicker(): BackupFileResult {
        val ctx = appContext ?: return BackupFileResult.Error("Storage unavailable")
        val launcher = openDocumentLauncher
            ?: return BackupFileResult.Error("System file picker is unavailable on this device. Use Local Backups below.")
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        val hasHandler = runCatching { intent.resolveActivity(ctx.packageManager) != null }.getOrDefault(false)
        if (!hasHandler) {
            return BackupFileResult.Error("System file picker is unavailable on this device. Place your backup in ${localBackupDirectoryPath()}.")
        }
        val outcome = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<PickerOutcome> { cont ->
                synchronized(pendingLock) {
                    pendingOpenContinuation?.cancel()
                    pendingOpenContinuation = cont
                }
                cont.invokeOnCancellation {
                    synchronized(pendingLock) {
                        if (pendingOpenContinuation === cont) pendingOpenContinuation = null
                    }
                }
                try {
                    launcher.launch(intent)
                } catch (_: Throwable) {
                    synchronized(pendingLock) {
                        if (pendingOpenContinuation === cont) pendingOpenContinuation = null
                    }
                    if (cont.isActive) cont.resume(PickerOutcome.LaunchFailed)
                }
            }
        }
        val uri = when (outcome) {
            is PickerOutcome.Picked -> outcome.uri
            PickerOutcome.Cancelled -> return BackupFileResult.Cancelled
            PickerOutcome.LaunchFailed -> return BackupFileResult.Error(
                "System file picker is unavailable on this device. Place your backup in ${localBackupDirectoryPath()}.",
            )
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("Unable to read selected file")
                BackupFileResult.Success(
                    displayPath = uri.lastPathSegment ?: uri.toString(),
                    content = text,
                )
            }.getOrElse { err ->
                BackupFileResult.Error(err.message ?: "Unable to read backup file")
            }
        }
    }
}
