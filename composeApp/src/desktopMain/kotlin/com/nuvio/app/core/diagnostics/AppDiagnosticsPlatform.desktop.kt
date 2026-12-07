package com.nuvio.app.core.diagnostics

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.backup.BackupFilePlatform
import com.nuvio.app.features.backup.BackupFileResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

internal actual object AppDiagnosticsPlatform {
    private val lock = Any()
    private var handlerInstalled = false

    private val rootDir: Path
        get() = DesktopStorage.rootDir.resolve("diagnostics")

    private fun diagFile(name: String): Path = rootDir.resolve(name)

    actual fun readLastCrash(): String? = synchronized(lock) {
        val path = diagFile("last_crash.txt")
        if (!Files.isRegularFile(path)) return@synchronized null
        runCatching { Files.readString(path, Charsets.UTF_8) }.getOrNull()
    }

    actual fun writeLastCrash(content: String?) {
        synchronized(lock) {
            val path = diagFile("last_crash.txt")
            if (content == null) {
                runCatching { Files.deleteIfExists(path) }
                return
            }
            runCatching {
                Files.createDirectories(path.parent)
                Files.writeString(path, content, Charsets.UTF_8)
            }
        }
    }

    actual fun readCrashAcknowledgedMarker(): String? = synchronized(lock) {
        val path = diagFile("crash_ack.txt")
        if (!Files.isRegularFile(path)) return@synchronized null
        runCatching { Files.readString(path, Charsets.UTF_8) }.getOrNull()
    }

    actual fun writeCrashAcknowledgedMarker(marker: String?) {
        synchronized(lock) {
            val path = diagFile("crash_ack.txt")
            if (marker == null) {
                runCatching { Files.deleteIfExists(path) }
                return
            }
            runCatching {
                Files.createDirectories(path.parent)
                Files.writeString(path, marker, Charsets.UTF_8)
            }
        }
    }

    actual fun readErrorLog(): String? = synchronized(lock) {
        val path = diagFile("error_log.txt")
        if (!Files.isRegularFile(path)) return@synchronized null
        runCatching { Files.readString(path, Charsets.UTF_8) }.getOrNull()
    }

    actual fun appendErrorLog(entryText: String, maxBytes: Int) {
        synchronized(lock) {
            val path = diagFile("error_log.txt")
            runCatching {
                Files.createDirectories(path.parent)
                val existing = if (Files.isRegularFile(path)) {
                    runCatching { Files.readString(path, Charsets.UTF_8) }.getOrDefault("")
                } else {
                    ""
                }
                val combined = existing + entryText
                val trimmed = if (combined.length > maxBytes) combined.takeLast(maxBytes) else combined
                Files.writeString(path, trimmed, Charsets.UTF_8)
            }
        }
    }

    actual fun clearErrorLog() {
        synchronized(lock) {
            runCatching { Files.deleteIfExists(diagFile("error_log.txt")) }
        }
    }

    actual fun memorySummary(): String {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val maxMb = runtime.maxMemory() / (1024L * 1024L)
        return "heap ${usedMb}/${maxMb}MB"
    }

    actual fun platformSummary(): String =
        "${System.getProperty("os.name").orEmpty()} ${System.getProperty("os.version").orEmpty()} (${System.getProperty("os.arch").orEmpty()})"

    actual fun installUncaughtHandler(onUncaught: (threadName: String, throwable: Throwable) -> Unit) {
        synchronized(lock) {
            if (handlerInstalled) return
            handlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    onUncaught(thread.name, throwable)
                } catch (_: Throwable) {
                } finally {
                    previous?.uncaughtException(thread, throwable)
                }
            }
        }
    }

    actual suspend fun exportReportFile(fileName: String, content: String): BackupFileResult = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(BackupFilePlatform.localBackupDirectoryPath())
            if (!dir.exists()) dir.mkdirs()
            val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = File(dir, safe)
            target.writeText(content, Charsets.UTF_8)
            BackupFileResult.Success(displayPath = target.absolutePath)
        }.getOrElse { err ->
            BackupFileResult.Error(err.message ?: "Unable to export diagnostics report")
        }
    }
}
