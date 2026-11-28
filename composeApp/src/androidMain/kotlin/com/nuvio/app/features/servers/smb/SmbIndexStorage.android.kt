package com.nuvio.app.features.servers.smb

import android.content.Context
import java.io.File

internal actual object SmbIndexStorage {
    private val lock = Any()
    private val SAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private var rootDir: File? = null
    private val memoryFallback = mutableMapOf<String, String>()

    fun initialize(context: Context) {
        synchronized(lock) {
            rootDir = File(context.applicationContext.filesDir, "smb-index")
        }
    }

    actual fun read(connectionId: String): String? = synchronized(lock) {
        val dir = rootDir ?: return@synchronized memoryFallback[connectionId]
        val file = indexFile(dir, connectionId)
        if (!file.isFile) return@synchronized null
        file.readText(Charsets.UTF_8)
    }

    actual fun write(connectionId: String, value: String?) {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                if (value == null) memoryFallback.remove(connectionId) else memoryFallback[connectionId] = value
                return
            }
            val file = indexFile(dir, connectionId)
            if (value == null) {
                if (file.exists()) file.delete()
                return
            }
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val temp = File(dir, "${file.name}.tmp")
            temp.writeText(value, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
    }

    actual fun clearAll() {
        synchronized(lock) {
            val dir = rootDir
            if (dir == null) {
                memoryFallback.clear()
                return
            }
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isFile) child.delete()
            }
        }
    }

    private fun indexFile(dir: File, connectionId: String): File {
        val safe = connectionId.replace(SAFE_NAME, "_")
        return File(dir, "$safe.json")
    }
}
