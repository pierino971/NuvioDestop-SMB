package com.nuvio.app.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.nuvio.app.features.backup.BackupFilePlatform
import com.nuvio.app.features.backup.BackupFileResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal actual object AppDiagnosticsPlatform {
    private val lock = Any()
    private var appContext: Context? = null
    private var rootDir: File? = null
    private var handlerInstalled = false

    fun initialize(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            appContext = appCtx
            rootDir = File(appCtx.filesDir, "diagnostics")
        }
    }

    private fun diagFile(name: String): File? {
        val dir = synchronized(lock) { rootDir } ?: return null
        return File(dir, name)
    }

    actual fun readLastCrash(): String? = synchronized(lock) {
        val file = diagFile("last_crash.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    actual fun writeLastCrash(content: String?) {
        synchronized(lock) {
            val file = diagFile("last_crash.txt") ?: return
            if (content == null) {
                runCatching { file.delete() }
                return
            }
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(content, Charsets.UTF_8)
            }
        }
    }

    actual fun readCrashAcknowledgedMarker(): String? = synchronized(lock) {
        val file = diagFile("crash_ack.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    actual fun writeCrashAcknowledgedMarker(marker: String?) {
        synchronized(lock) {
            val file = diagFile("crash_ack.txt") ?: return
            if (marker == null) {
                runCatching { file.delete() }
                return
            }
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(marker, Charsets.UTF_8)
            }
        }
    }

    actual fun readErrorLog(): String? = synchronized(lock) {
        val file = diagFile("error_log.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    actual fun appendErrorLog(entryText: String, maxBytes: Int) {
        synchronized(lock) {
            val file = diagFile("error_log.txt") ?: return
            runCatching {
                file.parentFile?.mkdirs()
                val existing = if (file.isFile && file.length() > maxBytes) {
                    val bytes = file.readBytes()
                    val keep = maxBytes / 2
                    val start = (bytes.size - keep).coerceAtLeast(0)
                    bytes.copyOfRange(start, bytes.size).decodeToString()
                } else if (file.isFile) {
                    file.readText(Charsets.UTF_8)
                } else {
                    ""
                }
                val combined = existing + entryText
                val trimmed = if (combined.length > maxBytes) {
                    combined.takeLast(maxBytes)
                } else {
                    combined
                }
                file.writeText(trimmed, Charsets.UTF_8)
            }
        }
    }

    actual fun clearErrorLog() {
        synchronized(lock) {
            diagFile("error_log.txt")?.let { runCatching { it.delete() } }
        }
    }

    actual fun memorySummary(): String {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val maxMb = runtime.maxMemory() / (1024L * 1024L)
        val sysInfo = runCatching {
            val ctx = synchronized(lock) { appContext } ?: return@runCatching ""
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching ""
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024L * 1024L)
            val totalMb = mi.totalMem / (1024L * 1024L)
            val low = if (mi.lowMemory) " LOW" else ""
            ", sys ${availMb}/${totalMb}MB avail$low"
        }.getOrDefault("")
        return "heap ${usedMb}/${maxMb}MB$sysInfo"
    }

    actual fun platformSummary(): String =
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"

    actual fun installUncaughtHandler(onUncaught: (threadName: String, throwable: Throwable) -> Unit) {
        synchronized(lock) {
            if (handlerInstalled) return
            handlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    onUncaught(thread.name, throwable)
                } catch (_: Throwable) {
                    // Never mask the original crash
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
