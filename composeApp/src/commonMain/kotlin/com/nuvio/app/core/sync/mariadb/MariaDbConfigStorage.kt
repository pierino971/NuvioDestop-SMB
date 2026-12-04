package com.nuvio.app.core.sync.mariadb

internal expect object MariaDbConfigStorage {
    fun loadConfig(): MariaDbConfig
    fun saveConfig(config: MariaDbConfig)
    fun loadLastSyncEpochMs(): Long?
    fun saveLastSyncEpochMs(epochMs: Long?)
}
