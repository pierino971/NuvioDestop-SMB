package com.nuvio.app.features.favorites

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

@OptIn(ExperimentalSerializationApi::class)
internal actual object FavoritesStorage {
    private val log = Logger.withTag("FavoritesStorage")
    private val lock = Any()
    private var rootDir: File? = null
    private const val STREAM_BUFFER_BYTES = 16 * 1024

    fun initialize(context: Context) {
        synchronized(lock) {
            rootDir = File(context.applicationContext.filesDir, "favorites")
        }
    }

    internal fun initializeForDirectory(directory: File) {
        synchronized(lock) {
            rootDir = directory
        }
    }

    actual fun loadPayload(profileId: Int): StoredFavoritesPayload = synchronized(lock) {
        val dir = rootDir ?: return@synchronized StoredFavoritesPayload()
        val file = profileFile(dir, profileId)
        if (!file.isFile) return@synchronized StoredFavoritesPayload()
        try {
            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                FavoritesPayloadCodec.json.decodeFromStream(StoredFavoritesPayload.serializer(), stream)
            }
        } catch (err: Throwable) {
            log.w(err) { "Discarding unreadable favorites file for profile $profileId" }
            runCatching { file.delete() }
            StoredFavoritesPayload()
        }
    }

    actual fun savePayload(profileId: Int, payload: StoredFavoritesPayload) {
        synchronized(lock) {
            val dir = rootDir ?: return
            val file = profileFile(dir, profileId)
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                    FavoritesPayloadCodec.json.encodeToStream(StoredFavoritesPayload.serializer(), payload, stream)
                    stream.flush()
                }
                if (!temp.renameTo(file)) {
                    if (file.exists()) file.delete()
                    if (!temp.renameTo(file)) {
                        temp.copyTo(file, overwrite = true)
                        temp.delete()
                    }
                }
            } catch (err: Throwable) {
                log.w(err) { "Failed to persist favorites file for profile $profileId" }
                runCatching { temp.delete() }
            }
        }
    }

    private fun profileFile(dir: File, profileId: Int): File =
        File(dir, "profile_$profileId.json")
}
