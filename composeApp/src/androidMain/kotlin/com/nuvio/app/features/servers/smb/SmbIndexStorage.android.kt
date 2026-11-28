package com.nuvio.app.features.servers.smb

internal actual object SmbIndexStorage {
    private val lock = Any()
    private val memory = mutableMapOf<String, String>()

    actual fun read(connectionId: String): String? = synchronized(lock) { memory[connectionId] }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            if (value == null) memory.remove(connectionId) else memory[connectionId] = value
        }
    }

    actual fun clearAll() {
        synchronized(lock) { memory.clear() }
    }
}
