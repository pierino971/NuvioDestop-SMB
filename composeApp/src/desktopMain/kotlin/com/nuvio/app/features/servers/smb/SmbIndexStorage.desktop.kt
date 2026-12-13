package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

@OptIn(ExperimentalSerializationApi::class)
internal actual object SmbIndexStorage {
    private val log = Logger.withTag("SmbIndexStorage")
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private val nfoSerializer = MapSerializer(
        String.serializer(),
        MapSerializer(String.serializer(), ParsedNfoMetadata.serializer()),
    )
    private var overrideRootDir: Path? = null
    private val rootDir: Path
        get() = overrideRootDir ?: DesktopStorage.cacheDir.resolve("smb-index")

    internal fun initializeForDirectory(directory: Path?) {
        synchronized(lock) {
            overrideRootDir = directory
        }
    }

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val file = indexFile(connectionId)
        if (!Files.isRegularFile(file)) return@synchronized null
        try {
            Files.readString(file, Charsets.UTF_8)
        } catch (oom: OutOfMemoryError) {
            log.e(oom) { "OutOfMemoryError reading raw SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "Out of memory reading SMB index for $connectionId", oom)
            null
        } catch (err: IOException) {
            log.w(err) { "I/O error reading raw SMB index for $connectionId; preserving file" }
            null
        } catch (err: Throwable) {
            if (err is Error) return@synchronized null
            log.w(err) { "Failed to read raw SMB index cache for $connectionId; discarding corrupt file" }
            runCatching { Files.deleteIfExists(file) }
            null
        }
    }

    actual fun write(connectionId: String, value: String?) = synchronized(lock) {
        val file = indexFile(connectionId)
        if (value == null) {
            runCatching { Files.deleteIfExists(file) }
            runCatching { Files.deleteIfExists(summaryFile(connectionId)) }
            runCatching { Files.deleteIfExists(nfoFile(connectionId)) }
            return@synchronized
        }
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            Files.writeString(temp, value, Charsets.UTF_8)
            moveAtomically(temp, file)
        } catch (err: Throwable) {
            log.w(err) { "Failed to write raw SMB index cache for $connectionId" }
            AppDiagnostics.recordError("SmbIndexStorage", "Failed to write SMB index for $connectionId", err)
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    actual fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? = synchronized(lock) {
        val file = indexFile(connectionId)
        if (!Files.isRegularFile(file)) return@synchronized null
        try {
            BufferedInputStream(Files.newInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                json.decodeFromStream(SmbConnectionIndex.serializer(), stream)
            }
        } catch (err: SerializationException) {
            log.w(err) { "Discarding corrupt SMB index cache for $connectionId" }
            runCatching { Files.deleteIfExists(file) }
            runCatching { Files.deleteIfExists(summaryFile(connectionId)) }
            null
        } catch (err: IllegalArgumentException) {
            log.w(err) { "Discarding malformed SMB index cache for $connectionId" }
            runCatching { Files.deleteIfExists(file) }
            runCatching { Files.deleteIfExists(summaryFile(connectionId)) }
            null
        } catch (oom: OutOfMemoryError) {
            log.e(oom) { "OutOfMemoryError loading SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "Out of memory loading SMB index for $connectionId", oom)
            null
        } catch (err: IOException) {
            log.w(err) { "I/O error loading SMB index for $connectionId; preserving file" }
            null
        } catch (err: Throwable) {
            log.w(err) { "Unexpected error loading SMB index for $connectionId; preserving file" }
            AppDiagnostics.recordError("SmbIndexStorage", "Failed to load SMB index for $connectionId", err)
            null
        }
    }

    actual fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) = synchronized(lock) {
        val file = indexFile(connectionId)
        if (index == null) {
            runCatching { Files.deleteIfExists(file) }
            runCatching { Files.deleteIfExists(summaryFile(connectionId)) }
            runCatching { Files.deleteIfExists(nfoFile(connectionId)) }
            return@synchronized
        }
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            BufferedOutputStream(Files.newOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                json.encodeToStream(SmbConnectionIndex.serializer(), index, stream)
                stream.flush()
            }
            moveAtomically(temp, file)
        } catch (err: Throwable) {
            log.w(err) { "Failed to stream-persist SMB index for $connectionId" }
            AppDiagnostics.recordError("SmbIndexStorage", "Failed to save SMB index for $connectionId", err)
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    actual fun readSummary(connectionId: String, json: Json): SmbIndexSummarySidecar? = synchronized(lock) {
        val file = summaryFile(connectionId)
        if (!Files.isRegularFile(file)) return@synchronized null
        try {
            BufferedInputStream(Files.newInputStream(file), 4 * 1024).use { stream ->
                json.decodeFromStream(SmbIndexSummarySidecar.serializer(), stream)
            }
        } catch (err: SerializationException) {
            runCatching { Files.deleteIfExists(file) }
            null
        } catch (err: IllegalArgumentException) {
            runCatching { Files.deleteIfExists(file) }
            null
        } catch (_: Throwable) {
            null
        }
    }

    actual fun writeSummary(connectionId: String, sidecar: SmbIndexSummarySidecar?, json: Json) = synchronized(lock) {
        val file = summaryFile(connectionId)
        if (sidecar == null) {
            runCatching { Files.deleteIfExists(file) }
            return@synchronized
        }
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            BufferedOutputStream(Files.newOutputStream(temp), 4 * 1024).use { stream ->
                json.encodeToStream(SmbIndexSummarySidecar.serializer(), sidecar, stream)
                stream.flush()
            }
            moveAtomically(temp, file)
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    actual fun readNfoCache(connectionId: String, json: Json): Map<String, Map<String, ParsedNfoMetadata>> =
        synchronized(lock) {
            val file = nfoFile(connectionId)
            if (!Files.isRegularFile(file)) return@synchronized emptyMap()
            try {
                BufferedInputStream(Files.newInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                    json.decodeFromStream(nfoSerializer, stream)
                }
            } catch (err: SerializationException) {
                runCatching { Files.deleteIfExists(file) }
                emptyMap()
            } catch (err: IllegalArgumentException) {
                runCatching { Files.deleteIfExists(file) }
                emptyMap()
            } catch (_: Throwable) {
                emptyMap()
            }
        }

    actual fun writeNfoCache(
        connectionId: String,
        cache: Map<String, Map<String, ParsedNfoMetadata>>?,
        json: Json,
    ) = synchronized(lock) {
        val file = nfoFile(connectionId)
        if (cache.isNullOrEmpty()) {
            runCatching { Files.deleteIfExists(file) }
            return@synchronized
        }
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            BufferedOutputStream(Files.newOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                json.encodeToStream(nfoSerializer, cache, stream)
                stream.flush()
            }
            moveAtomically(temp, file)
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    actual fun clearAll() = synchronized(lock) {
        val root = rootDir
        if (!Files.exists(root)) return@synchronized
        Files.list(root).use { stream ->
            stream.forEach { path -> runCatching { Files.deleteIfExists(path) } }
        }
    }

    private fun moveAtomically(temp: Path, target: Path) {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun indexFile(connectionId: String): Path {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return rootDir.resolve("$safe.json")
    }

    private fun summaryFile(connectionId: String): Path {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return rootDir.resolve("$safe.summary.json")
    }

    private fun nfoFile(connectionId: String): Path {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return rootDir.resolve("$safe.nfo.json")
    }
}
