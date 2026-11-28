@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.servers.smb

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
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
        @Suppress("CAST_NEVER_SUCCEEDS")
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null) as? String
    }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val fm = NSFileManager.defaultManager
            val path = filePath(connectionId)
            if (value == null) {
                if (fm.fileExistsAtPath(path)) {
                    fm.removeItemAtPath(path, error = null)
                }
                return
            }
            fm.createDirectoryAtPath(
                indexDir(),
                withIntermediateDirectories = true,
                attributes = null,
                error = null,
            )
            @Suppress("CAST_NEVER_SUCCEEDS")
            (value as NSString).writeToFile(
                path,
                atomically = true,
                encoding = NSUTF8StringEncoding,
                error = null,
            )
        }
    }

    actual fun clearAll() {
        synchronized(lock) {
            val dir = indexDir()
            val fm = NSFileManager.defaultManager
            if (fm.fileExistsAtPath(dir)) {
                fm.removeItemAtPath(dir, error = null)
            }
        }
    }
}
