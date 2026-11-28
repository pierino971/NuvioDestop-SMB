package com.nuvio.app.features.servers.smb

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal actual object SmbIndexStorage {
    private val lock = SynchronizedObject()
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
