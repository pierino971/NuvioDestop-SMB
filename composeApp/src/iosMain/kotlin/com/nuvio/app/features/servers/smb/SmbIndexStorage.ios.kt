@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.servers.smb

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.Json
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

internal actual object SmbIndexStorage {
    private val lock = SynchronizedObject()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")

    private fun indexDir(): String {
        val caches = (
            NSSearchPathForDirectoriesInDomains(
                NSCachesDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String
            ) ?: "${NSHomeDirectory()}/Library/Caches"
        return "$caches/smb-index"
    }

    private fun filePath(connectionId: String): String {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return "${indexDir()}/$safe.json"
    }

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val path = filePath(connectionId)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return@synchronized null
        NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
    }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val fm = NSFileManager.defaultManager
            val path = filePath(connectionId)
            if (value == null) {
                if (fm.fileExistsAtPath(path)) {
                    fm.removeItemAtPath(path, null)
                }
                return
            }
            fm.createDirectoryAtPath(
                indexDir(),
                true,
                null,
                null,
            )
            NSString.create(string = value).writeToFile(
                path,
                true,
                NSUTF8StringEncoding,
                null,
            )
        }
    }

    actual fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? {
        val raw = read(connectionId) ?: return null
        return runCatching { json.decodeFromString(SmbConnectionIndex.serializer(), raw) }
            .onFailure { write(connectionId, null) }
            .getOrNull()
    }

    actual fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: Json) {
        if (index == null) {
            write(connectionId, null)
            return
        }
        runCatching {
            write(connectionId, json.encodeToString(SmbConnectionIndex.serializer(), index))
        }
    }

    actual fun clearAll() {
        synchronized(lock) {
            val dir = indexDir()
            val fm = NSFileManager.defaultManager
            if (fm.fileExistsAtPath(dir)) {
                fm.removeItemAtPath(dir, null)
            }
        }
    }
}
