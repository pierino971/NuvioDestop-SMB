package com.nuvio.app.features.favorites

import android.content.Context
import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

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
        } catch (err: SerializationException) {
            log.w(err) { "Discarding corrupt favorites file for profile $profileId" }
            AppDiagnostics.recordError("FavoritesStorage", "Corrupt favorites JSON for profile $profileId; resetting", err)
            runCatching { file.delete() }
            StoredFavoritesPayload()
        } catch (err: IllegalArgumentException) {
            log.w(err) { "Discarding malformed favorites file for profile $profileId" }
            runCatching { file.delete() }
            StoredFavoritesPayload()
        } catch (oom: OutOfMemoryError) {
            log.e(oom) { "OutOfMemoryError loading favorites file for profile $profileId; preserving file" }
            AppDiagnostics.recordError("FavoritesStorage", "Out of memory loading favorites for profile $profileId", oom)
            StoredFavoritesPayload()
        } catch (err: IOException) {
            log.w(err) { "I/O error loading favorites file for profile $profileId; preserving file" }
            StoredFavoritesPayload()
        } catch (err: Throwable) {
            log.w(err) { "Unexpected error loading favorites file for profile $profileId; preserving file" }
            AppDiagnostics.recordError("FavoritesStorage", "Failed to load favorites for profile $profileId", err)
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
                AppDiagnostics.recordError("FavoritesStorage", "Failed to save favorites for profile $profileId", err)
                runCatching { temp.delete() }
            }
        }
    }

    private fun profileFile(dir: File, profileId: Int): File =
        File(dir, "profile_$profileId.json")
}
