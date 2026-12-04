package com.nuvio.app.core.sync.mariadb

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal actual object MariaDbConfigStorage {
    private const val PREF_NAME = "nuvio_mariadb_sync"
    private const val KEY_CONFIG = "config_json"
    private const val KEY_LAST_SYNC = "last_sync_epoch_ms"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    actual fun loadConfig(): MariaDbConfig {
        val raw = prefs?.getString(KEY_CONFIG, null)?.trim().orEmpty()
        if (raw.isEmpty()) return MariaDbConfig()
        return runCatching { json.decodeFromString<MariaDbConfig>(raw) }.getOrDefault(MariaDbConfig())
    }

    actual fun saveConfig(config: MariaDbConfig) {
        prefs?.edit()?.putString(KEY_CONFIG, json.encodeToString(config))?.apply()
    }

    actual fun loadLastSyncEpochMs(): Long? =
        prefs?.takeIf { it.contains(KEY_LAST_SYNC) }?.getLong(KEY_LAST_SYNC, 0L)?.takeIf { it > 0L }

    actual fun saveLastSyncEpochMs(epochMs: Long?) {
        prefs?.edit()?.apply {
            if (epochMs == null || epochMs <= 0L) remove(KEY_LAST_SYNC) else putLong(KEY_LAST_SYNC, epochMs)
        }?.apply()
    }
}
