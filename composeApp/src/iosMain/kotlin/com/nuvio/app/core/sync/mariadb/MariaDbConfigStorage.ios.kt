package com.nuvio.app.core.sync.mariadb

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSUserDefaults

internal actual object MariaDbConfigStorage {
    private const val KEY_CONFIG = "nuvio.mariadb.config_json"
    private const val KEY_LAST_SYNC = "nuvio.mariadb.last_sync_epoch_ms"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    actual fun loadConfig(): MariaDbConfig {
        val raw = NSUserDefaults.standardUserDefaults.stringForKey(KEY_CONFIG)?.trim().orEmpty()
        if (raw.isEmpty()) return MariaDbConfig()
        return runCatching { json.decodeFromString<MariaDbConfig>(raw) }.getOrDefault(MariaDbConfig())
    }

    actual fun saveConfig(config: MariaDbConfig) {
        NSUserDefaults.standardUserDefaults.setObject(json.encodeToString(config), forKey = KEY_CONFIG)
    }

    actual fun loadLastSyncEpochMs(): Long? {
        val raw = NSUserDefaults.standardUserDefaults.stringForKey(KEY_LAST_SYNC)?.trim().orEmpty()
        return raw.toLongOrNull()?.takeIf { it > 0L }
    }

    actual fun saveLastSyncEpochMs(epochMs: Long?) {
        if (epochMs == null || epochMs <= 0L) {
            NSUserDefaults.standardUserDefaults.removeObjectForKey(KEY_LAST_SYNC)
        } else {
            NSUserDefaults.standardUserDefaults.setObject(epochMs.toString(), forKey = KEY_LAST_SYNC)
        }
    }
}
