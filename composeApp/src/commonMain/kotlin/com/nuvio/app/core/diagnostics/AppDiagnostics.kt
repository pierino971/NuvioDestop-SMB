package com.nuvio.app.core.diagnostics

import co.touchlab.kermit.Logger
import com.nuvio.app.core.build.AppVersionPolicy
import com.nuvio.app.features.backup.BackupFilePlatform
import com.nuvio.app.features.backup.BackupFileResult
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.settings.AppBrandingRepository
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Clock

data class DiagnosticErrorEntry(
    val timestampEpochMs: Long,
    val tag: String,
    val message: String,
    val exceptionClass: String? = null,
    val stackTrace: String? = null,
    val isCrash: Boolean = false,
)

internal expect object AppDiagnosticsPlatform {
    fun readLastCrash(): String?
    fun writeLastCrash(content: String?)
    fun readCrashAcknowledgedMarker(): String?
    fun writeCrashAcknowledgedMarker(marker: String?)
    fun readErrorLog(): String?
    fun appendErrorLog(entryText: String, maxBytes: Int)
    fun clearErrorLog()
    fun memorySummary(): String
    fun platformSummary(): String
    fun installUncaughtHandler(onUncaught: (threadName: String, throwable: Throwable) -> Unit)
    suspend fun exportReportFile(fileName: String, content: String): BackupFileResult
}

object AppDiagnostics {
    private const val MAX_MEMORY_ENTRIES = 40
    private const val MAX_STACK_TRACE_CHARS = 2400
    private const val MAX_LOG_FILE_BYTES = 64 * 1024

    private val log = Logger.withTag("AppDiagnostics")
    private val lock = SynchronizedObject()
    private val ringBuffer = ArrayDeque<DiagnosticErrorEntry>(MAX_MEMORY_ENTRIES)
    private var handlerInstalled = false

    private val _recentErrors = MutableStateFlow<List<DiagnosticErrorEntry>>(emptyList())
    val recentErrors: StateFlow<List<DiagnosticErrorEntry>> = _recentErrors.asStateFlow()

    private val _lastCrashReport = MutableStateFlow<String?>(null)
    val lastCrashReport: StateFlow<String?> = _lastCrashReport.asStateFlow()

    private val _unseenCrashReport = MutableStateFlow<String?>(null)
    val unseenCrashReport: StateFlow<String?> = _unseenCrashReport.asStateFlow()

    fun install() {
        synchronized(lock) {
            if (handlerInstalled) return
            handlerInstalled = true
        }
        runCatching {
            AppDiagnosticsPlatform.installUncaughtHandler { threadName, throwable ->
                recordCrash(threadName, throwable)
            }
        }
        refreshFromDisk()
    }

    fun refreshFromDisk() {
        val lastCrash = runCatching { AppDiagnosticsPlatform.readLastCrash() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        val ackMarker = runCatching { AppDiagnosticsPlatform.readCrashAcknowledgedMarker() }
            .getOrNull()
            ?.trim()
        _lastCrashReport.value = lastCrash
        val crashMarker = lastCrash?.lineSequence()?.firstOrNull()?.trim()
        _unseenCrashReport.value = if (lastCrash != null && crashMarker != null && crashMarker != ackMarker) {
            lastCrash
        } else {
            null
        }
    }

    fun dismissUnseenCrash() {
        val report = _unseenCrashReport.value ?: _lastCrashReport.value
        val marker = report?.lineSequence()?.firstOrNull()?.trim()
        if (!marker.isNullOrBlank()) {
            runCatching { AppDiagnosticsPlatform.writeCrashAcknowledgedMarker(marker) }
        }
        _unseenCrashReport.value = null
    }

    fun recordError(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        isCrash: Boolean = false,
    ) {
        val now = runCatching { Clock.System.now().toEpochMilliseconds() }.getOrDefault(0L)
        val safeMessage = redactSensitive(message).take(600)
        val exClass = throwable?.let { it::class.simpleName ?: it::class.toString() }
        val stack = throwable?.let { formatStackTrace(it) }
        val entry = DiagnosticErrorEntry(
            timestampEpochMs = now,
            tag = tag,
            message = safeMessage,
            exceptionClass = exClass,
            stackTrace = stack,
            isCrash = isCrash,
        )
        val snapshot = synchronized(lock) {
            if (ringBuffer.size >= MAX_MEMORY_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(entry)
            ringBuffer.toList().asReversed()
        }
        _recentErrors.value = snapshot

        val formattedLine = formatEntryForLog(entry)
        runCatching {
            AppDiagnosticsPlatform.appendErrorLog(formattedLine, MAX_LOG_FILE_BYTES)
        }
        if (throwable != null && !isCrash) {
            log.w(throwable) { "[$tag] $safeMessage" }
        }
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        val now = runCatching { Clock.System.now().toEpochMilliseconds() }.getOrDefault(0L)
        val version = runCatching {
            "${AppVersionPolicy.displayVersionName} (${AppVersionPolicy.displayVersionCode})"
        }.getOrDefault("unknown")
        val platform = runCatching { AppDiagnosticsPlatform.platformSummary() }.getOrDefault("unknown")
        val memory = runCatching { AppDiagnosticsPlatform.memorySummary() }.getOrDefault("unknown")
        val exClass = throwable::class.simpleName ?: "Throwable"
        val safeMsg = redactSensitive(throwable.message.orEmpty()).ifBlank { "(no message)" }
        val stack = formatStackTrace(throwable)

        val report = buildString {
            appendLine("CRASH @$now | $exClass: ${safeMsg.take(180)}")
            appendLine("Version: $version")
            appendLine("Platform: $platform")
            appendLine("Memory: $memory")
            appendLine("Thread: $threadName")
            appendLine("Exception: $exClass: $safeMsg")
            if (stack.isNotBlank()) {
                appendLine("Stack trace:")
                appendLine(stack)
            }
        }
        runCatching { AppDiagnosticsPlatform.writeLastCrash(report) }
        _lastCrashReport.value = report
        recordError(
            tag = "Crash/$threadName",
            message = "$exClass: $safeMsg",
            throwable = throwable,
            isCrash = true,
        )
    }

    fun buildFullReport(): String {
        val version = runCatching {
            "${AppVersionPolicy.displayVersionName} (${AppVersionPolicy.displayVersionCode})"
        }.getOrDefault("unknown")
        val platform = runCatching { AppDiagnosticsPlatform.platformSummary() }.getOrDefault("unknown")
        val memory = runCatching { AppDiagnosticsPlatform.memorySummary() }.getOrDefault("unknown")
        val lastCrash = _lastCrashReport.value
            ?: runCatching { AppDiagnosticsPlatform.readLastCrash() }.getOrNull()
        val diskLog = runCatching { AppDiagnosticsPlatform.readErrorLog() }.getOrNull().orEmpty()
        val memEntries = _recentErrors.value

        val brandName = runCatching { AppBrandingRepository.effectiveAppName() }.getOrDefault("Nuvio")
        return buildString {
            appendLine("=== $brandName Diagnostics Report ===")
            appendLine("Version: $version")
            appendLine("Platform: $platform")
            appendLine("Memory: $memory")
            appendLine()
            appendLine("--- Last Recorded Crash ---")
            if (lastCrash.isNullOrBlank()) {
                appendLine("None")
            } else {
                appendLine(redactSensitive(lastCrash).trim())
            }
            appendLine()
            appendLine("--- Recent Runtime Errors (${memEntries.size}) ---")
            if (memEntries.isEmpty() && diskLog.isBlank()) {
                appendLine("None")
            } else if (diskLog.isNotBlank()) {
                appendLine(redactSensitive(diskLog).trim())
            } else {
                memEntries.forEach { entry ->
                    append(formatEntryForLog(entry))
                }
            }
        }
    }

    suspend fun exportReportToFile(): BackupFileResult {
        val now = runCatching { Clock.System.now().toEpochMilliseconds() }.getOrDefault(0L)
        val content = buildFullReport()
        val brandSlug = runCatching { AppBrandingRepository.effectiveAppName() }
            .getOrDefault("nuvio")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifEmpty { "nuvio" }
        return AppDiagnosticsPlatform.exportReportFile(
            fileName = "$brandSlug-diagnostics-$now.txt",
            content = content,
        )
    }

    fun clearLogs() {
        synchronized(lock) {
            ringBuffer.clear()
        }
        _recentErrors.value = emptyList()
        _lastCrashReport.value = null
        _unseenCrashReport.value = null
        runCatching { AppDiagnosticsPlatform.writeLastCrash(null) }
        runCatching { AppDiagnosticsPlatform.writeCrashAcknowledgedMarker(null) }
        runCatching { AppDiagnosticsPlatform.clearErrorLog() }
    }

    fun userMessageFor(throwable: Throwable, fallback: String): String {
        val raw = when {
            throwable is OutOfMemoryError -> "Low memory (${AppDiagnosticsPlatform.memorySummary()}). Try closing other apps or reducing indexed folders."
            throwable is ServerException -> throwable.message?.takeIf { it.isNotBlank() } ?: throwable.failure.name
            else -> throwable.message?.takeIf { it.isNotBlank() }
                ?: throwable::class.simpleName
                ?: fallback
        }
        val safe = redactSensitive(raw).trim()
        return if (safe.isEmpty()) fallback else safe.take(240)
    }

    internal fun redactSensitive(input: String): String {
        if (input.isEmpty()) return input
        var text = input
        // smb://user:pass@host or http(s)://user:pass@host or cifs://user:pass@host
        text = URL_CREDENTIALS_REGEX.replace(text) { match ->
            "${match.groupValues[1]}***:***@"
        }
        // Authorization: Bearer xxx / Basic xxx
        text = AUTH_HEADER_REGEX.replace(text) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        // JSON or query params: password=..., token=..., api_key=..., apikey=..., secret=...
        text = KV_SECRET_REGEX.replace(text) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        text = JSON_SECRET_REGEX.replace(text) { match ->
            "${match.groupValues[1]}[REDACTED]\""
        }
        return text
    }

    private fun formatStackTrace(throwable: Throwable): String {
        val raw = runCatching { throwable.stackTraceToString() }.getOrDefault(throwable.toString())
        val redacted = redactSensitive(raw)
        return if (redacted.length <= MAX_STACK_TRACE_CHARS) {
            redacted
        } else {
            redacted.take(MAX_STACK_TRACE_CHARS) + "\n... (truncated)"
        }
    }

    private fun formatEntryForLog(entry: DiagnosticErrorEntry): String = buildString {
        val kind = if (entry.isCrash) "CRASH" else "ERROR"
        append("[$kind @${entry.timestampEpochMs}] [${entry.tag}] ${entry.message}")
        if (!entry.exceptionClass.isNullOrBlank()) {
            append(" (${entry.exceptionClass})")
        }
        appendLine()
        val firstFrames = entry.stackTrace
            ?.lineSequence()
            ?.take(8)
            ?.joinToString("\n")
        if (!firstFrames.isNullOrBlank()) {
            appendLine(firstFrames)
        }
    }

    private val URL_CREDENTIALS_REGEX = Regex(
        """((?:smb|cifs|https?|ftp)://)([^/\s:@]+:[^/\s@]+)@""",
        RegexOption.IGNORE_CASE,
    )
    private val AUTH_HEADER_REGEX = Regex(
        """(Authorization\s*[:=]\s*(?:Bearer|Basic|Token)\s+)[^\s,;"]+""",
        RegexOption.IGNORE_CASE,
    )
    private val KV_SECRET_REGEX = Regex(
        """(\b(?:password|passwd|pass|token|access_token|refresh_token|api_key|apikey|secret|auth)\s*=\s*)[^\s&;,\]"']+""",
        RegexOption.IGNORE_CASE,
    )
    private val JSON_SECRET_REGEX = Regex(
        """("(?:password|passwd|token|access_token|refresh_token|api_key|apikey|secret)"\s*:\s*")[^"]*["]""",
        RegexOption.IGNORE_CASE,
    )
}
