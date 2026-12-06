package com.nuvio.app.features.servers.smb

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

@OptIn(ExperimentalSerializationApi::class)
internal actual object SmbIndexStorage {
    private val log = Logger.withTag("SmbIndexStorage")
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private val rootDir: Path
        get() = DesktopStorage.cacheDir.resolve("smb-index")

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val file = indexFile(connectionId)
        if (!Files.isRegularFile(file)) return@synchronized null
        try {
            Files.readString(file, Charsets.UTF_8)
        } catch (err: Throwable) {
            log.w(err) { "Failed to read raw SMB index cache for $connectionId; discarding corrupt file" }
            runCatching { Files.deleteIfExists(file) }
            null
        }
    }

    actual fun write(connectionId: String, value: String?) = synchronized(lock) {
        val file = indexFile(connectionId)
        if (value == null) {
            runCatching { Files.deleteIfExists(file) }
            return@synchronized
        }
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            Files.writeString(temp, value, Charsets.UTF_8)
            moveAtomically(temp, file)
        } catch (err: Throwable) {
            log.w(err) { "Failed to write raw SMB index cache for $connectionId" }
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
        } catch (err: Throwable) {
            log.w(err) { "Discarding corrupt/unreadable SMB index cache for $connectionId" }
            runCatching { Files.deleteIfExists(file) }
            null
        }
    }

    actual fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) = synchronized(lock) {
        val file = indexFile(connectionId)
        if (index == null) {
            runCatching { Files.deleteIfExists(file) }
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
}
