package com.nuvio.app.features.library

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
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
internal actual object LibraryStorage {
    private const val preferencesName = "nuvio_library"
    private fun payloadKey(profileId: Int) = "library_payload_$profileId"

    private val log = Logger.withTag("LibraryStorage")
    private val lock = Any()
    private var appContext: Context? = null
    private var rootDir: File? = null
    private var legacyPreferences: SharedPreferences? = null

    fun initialize(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            appContext = appCtx
            rootDir = File(appCtx.filesDir, "library")
            legacyPreferences = null
        }
    }

    internal fun initializeForDirectory(directory: File) {
        synchronized(lock) {
            appContext = null
            rootDir = directory
            legacyPreferences = null
        }
    }

    actual fun loadPayload(profileId: Int): String? = synchronized(lock) {
        val dir = rootDir
        if (dir != null) {
            val file = profileFile(dir, profileId)
            if (file.isFile) {
                return@synchronized try {
                    file.readText(Charsets.UTF_8)
                } catch (err: Throwable) {
                    log.w(err) { "Failed to read library file for profile $profileId; resetting corrupt file" }
                    runCatching { file.delete() }
                    null
                }
            }
        }
        loadAndMigrateLegacyRaw(profileId)
    }

    actual fun savePayload(profileId: Int, payload: String) {
        synchronized(lock) {
            val dir = rootDir ?: return
            val file = profileFile(dir, profileId)
            val temp = File(dir, "${file.name}.tmp")
            try {
                if (!dir.exists()) dir.mkdirs()
                temp.writeText(payload, Charsets.UTF_8)
                replaceAtomically(temp, file)
                clearLegacyKey(profileId)
            } catch (err: Throwable) {
                log.w(err) { "Failed to persist raw library payload for profile $profileId" }
                runCatching { temp.delete() }
            }
        }
    }

    actual fun loadStoredPayload(profileId: Int): StoredLibraryPayload = synchronized(lock) {
        val dir = rootDir
        if (dir != null) {
            val file = profileFile(dir, profileId)
            if (file.isFile) {
                return@synchronized try {
                    BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { stream ->
                        LibraryStoragePayloadCodec.json.decodeFromStream(
                            StoredLibraryPayload.serializer(),
                            stream,
                        )
                    }
                } catch (err: Throwable) {
                    log.w(err) { "Discarding unreadable library file for profile $profileId" }
                    runCatching { file.delete() }
                    StoredLibraryPayload()
                }
            }
        }

        val legacyRaw = loadAndMigrateLegacyRaw(profileId)?.trim().orEmpty()
        if (legacyRaw.isEmpty()) return@synchronized StoredLibraryPayload()
        val decoded = LibraryStoragePayloadCodec.decode(legacyRaw)
        val migrated = if (dir != null) {
            writeStoredPayloadLocked(dir, profileId, decoded)
        } else {
            false
        }
        if (migrated) {
            clearLegacyKey(profileId)
        }
        decoded
    }

    actual fun saveStoredPayload(profileId: Int, payload: StoredLibraryPayload) {
        synchronized(lock) {
            val dir = rootDir ?: return
            if (writeStoredPayloadLocked(dir, profileId, payload)) {
                clearLegacyKey(profileId)
            }
        }
    }

    private fun writeStoredPayloadLocked(
        dir: File,
        profileId: Int,
        payload: StoredLibraryPayload,
    ): Boolean {
        val file = profileFile(dir, profileId)
        val temp = File(dir, "${file.name}.tmp")
        return try {
            if (!dir.exists()) dir.mkdirs()
            BufferedOutputStream(FileOutputStream(temp), STREAM_BUFFER_BYTES).use { stream ->
                LibraryStoragePayloadCodec.json.encodeToStream(
                    StoredLibraryPayload.serializer(),
                    payload,
                    stream,
                )
                stream.flush()
            }
            replaceAtomically(temp, file)
            true
        } catch (err: Throwable) {
            log.w(err) { "Failed to persist library file for profile $profileId" }
            runCatching { temp.delete() }
            false
        }
    }

    private fun legacyPrefsFile(context: Context): File =
        File(File(context.filesDir.parentFile, "shared_prefs"), "$preferencesName.xml")

    private fun openLegacyPreferencesIfPresent(): SharedPreferences? {
        legacyPreferences?.let { return it }
        val ctx = appContext ?: return null
        val xmlFile = legacyPrefsFile(ctx)
        if (!xmlFile.isFile) return null
        return try {
            ctx.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).also {
                legacyPreferences = it
            }
        } catch (err: Throwable) {
            log.w(err) { "Failed to open legacy library SharedPreferences; deleting corrupt/oversized legacy XML" }
            deleteLegacyPreferencesLocked(ctx)
            null
        }
    }

    private fun loadAndMigrateLegacyRaw(profileId: Int): String? {
        val prefs = openLegacyPreferencesIfPresent() ?: return null
        val key = payloadKey(profileId)
        return try {
            if (!prefs.contains(key)) return null
            prefs.getString(key, null)
        } catch (err: Throwable) {
            log.w(err) { "Failed to read legacy library SharedPreferences for profile $profileId; removing broken legacy store" }
            val ctx = appContext
            if (ctx != null) {
                deleteLegacyPreferencesLocked(ctx)
            } else {
                clearLegacyKey(profileId)
            }
            null
        }
    }

    private fun clearLegacyKey(profileId: Int) {
        val prefs = openLegacyPreferencesIfPresent() ?: return
        val key = payloadKey(profileId)
        runCatching {
            if (prefs.contains(key)) {
                prefs.edit().remove(key).commit()
            }
            if (prefs.all.isEmpty()) {
                appContext?.let(::deleteLegacyPreferencesLocked)
            }
        }
    }

    private fun deleteLegacyPreferencesLocked(context: Context) {
        legacyPreferences = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.deleteSharedPreferences(preferencesName)
            } else {
                legacyPrefsFile(context).delete()
            }
        }
    }

    private fun replaceAtomically(temp: File, target: File) {
        if (temp.renameTo(target)) return
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private fun profileFile(dir: File, profileId: Int): File =
        File(dir, "profile_$profileId.json")

    private const val STREAM_BUFFER_BYTES = 16 * 1024
}
