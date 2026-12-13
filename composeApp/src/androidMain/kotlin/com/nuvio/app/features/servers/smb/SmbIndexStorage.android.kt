package com.nuvio.app.features.servers.smb

import android.content.Context
import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

@OptIn(ExperimentalSerializationApi::class)
internal actual object SmbIndexStorage {
    private val log = Logger.withTag("SmbIndexStorage")
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private var rootDir: File? = null
    private val memoryFallback = mutableMapOf<String, String>()
    private val summaryMemoryFallback = mutableMapOf<String, SmbIndexSummarySidecar>()
    private val nfoMemoryFallback = mutableMapOf<String, Map<String, Map<String, ParsedNfoMetadata>>>()
    private val nfoSerializer = MapSerializer(
        String.serializer(),
        MapSerializer(String.serializer(), ParsedNfoMetadata.serializer()),
    )
    private const val STREAM_BUFFER_BYTES = 32 * 1024

    fun initialize(context: Context) {
        synchronized(lock) {
            rootDir = File(context.applicationContext.filesDir, "smb-index")
        }
    }

    internal fun initializeForDirectory(directory: File) {
        synchronized(lock) {
            rootDir = directory
        }
    }

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            file.readText(Charsets.UTF_8)
        } catch (oom: OutOfMemoryError) {
            log.e(oom) { "OutOfMemoryError reading raw SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "Out of memory reading SMB index for $connectionId", oom)
            null
        } catch (err: IOException) {
            log.w(err) { "I/O error reading raw SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "I/O error reading SMB index for $connectionId", err)
            null
        } catch (err: Throwable) {
            if (err is Error) {
                AppDiagnostics.recordError("SmbIndexStorage", "Fatal error reading SMB index for $connectionId", err)
                return@synchronized null
            }
            log.w(err) { "Failed to read raw SMB index cache for $connectionId; discarding corrupt file" }
            runCatching { file.delete() }
            null
        }
    }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (value == null) {
                    memoryFallback.remove(connectionId)
                    summaryMemoryFallback.remove(connectionId)
                    nfoMemoryFallback.remove(connectionId)
                } else {
                    memoryFallback[connectionId] = value
                }
                return
            }
            val file = indexFile(dir, connectionId)
            if (value == null) {
                if (file.exists()) file.delete()
                summaryFile(dir, connectionId).takeIf { it.exists() }?.delete()
                nfoFile(dir, connectionId).takeIf { it.exists() }?.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                temp.writeText(value, Charsets.UTF_8)
                replaceAtomically(temp, file)
            } catch (err: Throwable) {
                log.w(err) { "Failed to write raw SMB index cache for $connectionId" }
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to write SMB index for $connectionId", err)
                runCatching { temp.delete() }
            }
        }
    }

    actual fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]?.let { raw ->
            try {
                json.decodeFromString(SmbConnectionIndex.serializer(), raw)
            } catch (err: SerializationException) {
                memoryFallback.remove(connectionId)
                null
            } catch (err: Throwable) {
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to decode in-memory SMB index for $connectionId", err)
                null
            }
        }
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                json.decodeFromStream(SmbConnectionIndex.serializer(), stream)
            }
        } catch (err: SerializationException) {
            log.w(err) { "Discarding corrupt SMB index cache for $connectionId" }
            AppDiagnostics.recordError("SmbIndexStorage", "Corrupt SMB index cache for $connectionId; resetting", err)
            runCatching { file.delete() }
            runCatching { summaryFile(dir, connectionId).delete() }
            null
        } catch (err: IllegalArgumentException) {
            log.w(err) { "Discarding malformed SMB index cache for $connectionId" }
            AppDiagnostics.recordError("SmbIndexStorage", "Malformed SMB index cache for $connectionId; resetting", err)
            runCatching { file.delete() }
            runCatching { summaryFile(dir, connectionId).delete() }
            null
        } catch (oom: OutOfMemoryError) {
            // Never delete the index file on OOM — deleting causes an infinite re-scan crash loop on relaunch.
            log.e(oom) { "OutOfMemoryError loading SMB index for $connectionId (${file.length()} bytes); preserving file" }
            AppDiagnostics.recordError(
                "SmbIndexStorage",
                "Out of memory loading SMB index for $connectionId (${file.length() / 1024} KB)",
                oom,
            )
            null
        } catch (err: IOException) {
            log.w(err) { "I/O error loading SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "I/O error loading SMB index for $connectionId", err)
            null
        } catch (err: Throwable) {
            log.w(err) { "Unexpected error loading SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "Failed to load SMB index for $connectionId", err)
            null
        }
    }

    actual fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (index == null) {
                    memoryFallback.remove(connectionId)
                    summaryMemoryFallback.remove(connectionId)
                    nfoMemoryFallback.remove(connectionId)
                } else {
                    try {
                        memoryFallback[connectionId] = json.encodeToString(SmbConnectionIndex.serializer(), index)
                    } catch (err: Throwable) {
                        AppDiagnostics.recordError("SmbIndexStorage", "Failed to serialize SMB index in memory", err)
                    }
                }
                return
            }
            val file = indexFile(dir, connectionId)
            if (index == null) {
                if (file.exists()) file.delete()
                summaryFile(dir, connectionId).takeIf { it.exists() }?.delete()
                nfoFile(dir, connectionId).takeIf { it.exists() }?.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                    json.encodeToStream(SmbConnectionIndex.serializer(), index, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (err: Throwable) {
                log.w(err) { "Failed to stream-persist SMB index for $connectionId" }
                AppDiagnostics.recordError("SmbIndexStorage", "Failed to save SMB index for $connectionId", err)
                runCatching { temp.delete() }
            }
        }
    }

    actual fun readSummary(connectionId: String, json: Json): SmbIndexSummarySidecar? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized summaryMemoryFallback[connectionId]
        val file = summaryFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            BufferedInputStream(FileInputStream(file), 4 * 1024).use { stream ->
                json.decodeFromStream(SmbIndexSummarySidecar.serializer(), stream)
            }
        } catch (err: SerializationException) {
            runCatching { file.delete() }
            null
        } catch (err: IllegalArgumentException) {
            runCatching { file.delete() }
            null
        } catch (_: Throwable) {
            null
        }
    }

    actual fun writeSummary(connectionId: String, sidecar: SmbIndexSummarySidecar?, json: Json) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (sidecar == null) summaryMemoryFallback.remove(connectionId)
                else summaryMemoryFallback[connectionId] = sidecar
                return
            }
            val file = summaryFile(dir, connectionId)
            if (sidecar == null) {
                if (file.exists()) file.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), 4 * 1024).use { stream ->
                    json.encodeToStream(SmbIndexSummarySidecar.serializer(), sidecar, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (_: Throwable) {
                runCatching { temp.delete() }
            }
        }
    }

    actual fun readNfoCache(connectionId: String, json: Json): Map<String, Map<String, ParsedNfoMetadata>> =
        synchronized(lock) {
            val dir = rootDir ?: return@synchronized nfoMemoryFallback[connectionId].orEmpty()
            val file = nfoFile(dir, connectionId)
            if (!file.isFile) return@synchronized emptyMap()
            try {
                BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                    json.decodeFromStream(nfoSerializer, stream)
                }
            } catch (err: SerializationException) {
                runCatching { file.delete() }
                emptyMap()
            } catch (err: IllegalArgumentException) {
                runCatching { file.delete() }
                emptyMap()
            } catch (_: Throwable) {
                emptyMap()
            }
        }

    actual fun writeNfoCache(
        connectionId: String,
        cache: Map<String, Map<String, ParsedNfoMetadata>>?,
        json: Json,
    ) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (cache.isNullOrEmpty()) nfoMemoryFallback.remove(connectionId)
                else nfoMemoryFallback[connectionId] = cache
                return
            }
            val file = nfoFile(dir, connectionId)
            if (cache.isNullOrEmpty()) {
                if (file.exists()) file.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                    json.encodeToStream(nfoSerializer, cache, stream)
                    stream.flush()
                }
                replaceAtomically(temp, file)
            } catch (_: Throwable) {
                runCatching { temp.delete() }
            }
        }
    }

    actual fun clearAll() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
                summaryMemoryFallback.clear()
                nfoMemoryFallback.clear()
                return
            }
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile) child.delete()
            }
        }
    }

    private fun replaceAtomically(temp: File, file: File) {
        if (temp.renameTo(file)) return
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    private fun indexFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.json")
    }

    private fun summaryFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.summary.json")
    }

    private fun nfoFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.nfo.json")
    }
}
