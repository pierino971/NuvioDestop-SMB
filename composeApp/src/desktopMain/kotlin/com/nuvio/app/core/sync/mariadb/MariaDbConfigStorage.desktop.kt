package com.nuvio.app.core.sync.mariadb

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files

internal actual object MariaDbConfigStorage {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val configFile
        get() = DesktopStorage.rootDir.resolve("mariadb-config.json")

    private val lastSyncFile
        get() = DesktopStorage.rootDir.resolve("mariadb-last-sync")

    actual fun loadConfig(): MariaDbConfig = runCatching {
        if (!Files.isRegularFile(configFile)) return@runCatching MariaDbConfig()
        val raw = Files.readString(configFile).trim()
        if (raw.isEmpty()) MariaDbConfig() else json.decodeFromString<MariaDbConfig>(raw)
    }.getOrDefault(MariaDbConfig())

    actual fun saveConfig(config: MariaDbConfig) {
        runCatching {
            Files.createDirectories(configFile.parent)
            Files.writeString(configFile, json.encodeToString(config))
        }
    }

    actual fun loadLastSyncEpochMs(): Long? = runCatching {
        if (!Files.isRegularFile(lastSyncFile)) return@runCatching null
        Files.readString(lastSyncFile).trim().toLongOrNull()?.takeIf { it > 0L }
    }.getOrNull()

    actual fun saveLastSyncEpochMs(epochMs: Long?) {
        runCatching {
            if (epochMs == null || epochMs <= 0L) {
                Files.deleteIfExists(lastSyncFile)
            } else {
                Files.createDirectories(lastSyncFile.parent)
                Files.writeString(lastSyncFile, epochMs.toString())
            }
        }
    }
}
