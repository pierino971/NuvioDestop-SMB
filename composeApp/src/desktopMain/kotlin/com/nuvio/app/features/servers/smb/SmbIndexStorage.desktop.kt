package com.nuvio.app.features.servers.smb

import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal actual object SmbIndexStorage {
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private val rootDir: Path
        get() = DesktopStorage.cacheDir.resolve("smb-index")

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val file = indexFile(connectionId)
        if (!Files.isRegularFile(file)) return@synchronized null
        Files.readString(file, Charsets.UTF_8)
    }

    actual fun write(connectionId: String, value: String?) = synchronized(lock) {
        val file = indexFile(connectionId)
        if (value == null) {
            Files.deleteIfExists(file)
            return@synchronized
        }
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("${file.fileName}.tmp")
        Files.writeString(temp, value, Charsets.UTF_8)
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    actual fun clearAll() = synchronized(lock) {
        val root = rootDir
        if (!Files.exists(root)) return@synchronized
        Files.list(root).use { stream ->
            stream.forEach { path -> runCatching { Files.deleteIfExists(path) } }
        }
    }

    private fun indexFile(connectionId: String): Path {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return rootDir.resolve("$safe.json")
    }
}
