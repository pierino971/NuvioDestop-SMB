@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.core.diagnostics

import com.nuvio.app.features.backup.BackupFilePlatform
import com.nuvio.app.features.backup.BackupFileResult
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

internal actual object AppDiagnosticsPlatform {
    private val lock = SynchronizedObject()

    private fun diagDir(): String {
        val caches = (
            NSSearchPathForDirectoriesInDomains(
                NSCachesDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String
            ) ?: "${NSHomeDirectory()}/Library/Caches"
        return "$caches/diagnostics"
    }

    private fun diagPath(name: String): String = "${diagDir()}/$name"

    private fun readText(name: String): String? = synchronized(lock) {
        val path = diagPath(name)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return@synchronized null
        NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
    }

    private fun writeText(name: String, content: String?) {
        synchronized(lock) {
            val fm = NSFileManager.defaultManager
            val path = diagPath(name)
            if (content == null) {
                if (fm.fileExistsAtPath(path)) fm.removeItemAtPath(path, null)
                return
            }
            fm.createDirectoryAtPath(diagDir(), true, null, null)
            NSString.create(string = content).writeToFile(path, true, NSUTF8StringEncoding, null)
        }
    }

    actual fun readLastCrash(): String? = readText("last_crash.txt")

    actual fun writeLastCrash(content: String?) = writeText("last_crash.txt", content)

    actual fun readCrashAcknowledgedMarker(): String? = readText("crash_ack.txt")

    actual fun writeCrashAcknowledgedMarker(marker: String?) = writeText("crash_ack.txt", marker)

    actual fun readErrorLog(): String? = readText("error_log.txt")

    actual fun appendErrorLog(entryText: String, maxBytes: Int) {
        synchronized(lock) {
            val existing = readText("error_log.txt").orEmpty()
            val combined = existing + entryText
            val trimmed = if (combined.length > maxBytes) combined.takeLast(maxBytes) else combined
            writeText("error_log.txt", trimmed)
        }
    }

    actual fun clearErrorLog() = writeText("error_log.txt", null)

    actual fun memorySummary(): String = "iOS"

    actual fun platformSummary(): String = "iOS"

    actual fun installUncaughtHandler(onUncaught: (threadName: String, throwable: Throwable) -> Unit) {
        // Kotlin/Native crash reporting handled via runtime errors & Sentry when enabled.
    }

    actual suspend fun exportReportFile(fileName: String, content: String): BackupFileResult {
        val dir = BackupFilePlatform.localBackupDirectoryPath()
        val fm = NSFileManager.defaultManager
        fm.createDirectoryAtPath(dir, true, null, null)
        val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetPath = "$dir/$safe"
        val ok = NSString.create(string = content).writeToFile(targetPath, true, NSUTF8StringEncoding, null)
        return if (ok) {
            BackupFileResult.Success(displayPath = targetPath)
        } else {
            BackupFileResult.Error("Unable to export diagnostics report")
        }
    }
}
