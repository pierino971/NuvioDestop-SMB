package com.nuvio.app.features.servers.smb

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

@OptIn(ExperimentalSerializationApi::class)
internal actual object SmbIndexStorage {
    private val log = Logger.withTag("SmbIndexStorage")
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private var rootDir: File? = null
    private val memoryFallback = mutableMapOf<String, String>()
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
        } catch (err: Throwable) {
            log.w(err) { "Failed to read raw SMB index cache for $connectionId; discarding corrupt file" }
            runCatching { file.delete() }
            null
        }
    }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (value == null) memoryFallback.remove(connectionId) else memoryFallback[connectionId] = value
                return
            }
            val file = indexFile(dir, connectionId)
            if (value == null) {
                if (file.exists()) file.delete()
                return
            }
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                temp.writeText(value, Charsets.UTF_8)
                replaceAtomically(temp, file)
            } catch (err: Throwable) {
                log.w(err) { "Failed to write raw SMB index cache for $connectionId" }
                runCatching { temp.delete() }
            }
        }
    }

    actual fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]?.let { raw ->
            try {
                json.decodeFromString(SmbConnectionIndex.serializer(), raw)
            } catch (_: Throwable) {
                memoryFallback.remove(connectionId)
                null
            }
        }
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        try {
            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                json.decodeFromStream(SmbConnectionIndex.serializer(), stream)
            }
        } catch (err: Throwable) {
            log.w(err) { "Discarding corrupt/unreadable SMB index cache for $connectionId" }
            runCatching { file.delete() }
            null
        }
    }

    actual fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (index == null) {
                    memoryFallback.remove(connectionId)
                } else {
                    try {
                        memoryFallback[connectionId] = json.encodeToString(SmbConnectionIndex.serializer(), index)
                    } catch (_: Throwable) {
                    }
                }
                return
            }
            val file = indexFile(dir, connectionId)
            if (index == null) {
                if (file.exists()) file.delete()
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
                runCatching { temp.delete() }
            }
        }
    }

    actual fun clearAll() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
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
}
