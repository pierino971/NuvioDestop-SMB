@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.servers.smb

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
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
    private val nfoSerializer = MapSerializer(
        String.serializer(),
        MapSerializer(String.serializer(), ParsedNfoMetadata.serializer()),
    )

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

    private fun summaryPath(connectionId: String): String {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return "${indexDir()}/$safe.summary.json"
    }

    private fun nfoPath(connectionId: String): String {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return "${indexDir()}/$safe.nfo.json"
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
                if (fm.fileExistsAtPath(path)) fm.removeItemAtPath(path, null)
                val sumPath = summaryPath(connectionId)
                if (fm.fileExistsAtPath(sumPath)) fm.removeItemAtPath(sumPath, null)
                val nfo = nfoPath(connectionId)
                if (fm.fileExistsAtPath(nfo)) fm.removeItemAtPath(nfo, null)
                return
            }
            fm.createDirectoryAtPath(indexDir(), true, null, null)
            NSString.create(string = value).writeToFile(path, true, NSUTF8StringEncoding, null)
        }
    }

    actual fun readIndex(connectionId: String, json: Json): SmbConnectionIndex? {
        val raw = read(connectionId) ?: return null
        return try {
            json.decodeFromString(SmbConnectionIndex.serializer(), raw)
        } catch (_: SerializationException) {
            write(connectionId, null)
            null
        } catch (_: IllegalArgumentException) {
            write(connectionId, null)
            null
        } catch (_: Throwable) {
            null
        }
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

    actual fun readSummary(connectionId: String, json: Json): SmbIndexSummarySidecar? = synchronized(lock) {
        val path = summaryPath(connectionId)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return@synchronized null
        val raw = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) ?: return@synchronized null
        try {
            json.decodeFromString(SmbIndexSummarySidecar.serializer(), raw)
        } catch (_: SerializationException) {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
            null
        } catch (_: Throwable) {
            null
        }
    }

    actual fun writeSummary(connectionId: String, sidecar: SmbIndexSummarySidecar?, json: Json) {
        synchronized(lock) {
            val fm = NSFileManager.defaultManager
            val path = summaryPath(connectionId)
            if (sidecar == null) {
                if (fm.fileExistsAtPath(path)) fm.removeItemAtPath(path, null)
                return
            }
            fm.createDirectoryAtPath(indexDir(), true, null, null)
            runCatching {
                val raw = json.encodeToString(SmbIndexSummarySidecar.serializer(), sidecar)
                NSString.create(string = raw).writeToFile(path, true, NSUTF8StringEncoding, null)
            }
        }
    }

    actual fun readNfoCache(connectionId: String, json: Json): Map<String, Map<String, ParsedNfoMetadata>> =
        synchronized(lock) {
            val path = nfoPath(connectionId)
            if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return@synchronized emptyMap()
            val raw = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) ?: return@synchronized emptyMap()
            try {
                json.decodeFromString(nfoSerializer, raw)
            } catch (_: SerializationException) {
                NSFileManager.defaultManager.removeItemAtPath(path, null)
                emptyMap()
            } catch (_: Throwable) {
                emptyMap()
            }
        }

    actual fun writeNfoCache(
        connectionId: String,
        cache: Map<String, Map<String, ParsedNfoMetadata>>?,
        json: Json,
    ) {
        synchronized(lock) {
            val fm = NSFileManager.defaultManager
            val path = nfoPath(connectionId)
            if (cache.isNullOrEmpty()) {
                if (fm.fileExistsAtPath(path)) fm.removeItemAtPath(path, null)
                return
            }
            fm.createDirectoryAtPath(indexDir(), true, null, null)
            runCatching {
                val raw = json.encodeToString(nfoSerializer, cache)
                NSString.create(string = raw).writeToFile(path, true, NSUTF8StringEncoding, null)
            }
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
