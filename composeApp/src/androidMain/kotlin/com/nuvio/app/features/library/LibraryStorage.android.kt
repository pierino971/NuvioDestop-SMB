package com.nuvio.app.features.library

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Xml
import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

@OptIn(ExperimentalSerializationApi::class)
internal actual object LibraryStorage {
    private const val preferencesName = "nuvio_library"
    private const val MAX_LEGACY_PREFS_BYTES = 2L * 1024L * 1024L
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
                } catch (oom: OutOfMemoryError) {
                    log.e(oom) { "OutOfMemoryError reading raw library file for profile $profileId; preserving file" }
                    AppDiagnostics.recordError("LibraryStorage", "Out of memory reading library for profile $profileId", oom)
                    null
                } catch (err: IOException) {
                    log.w(err) { "I/O error reading raw library file for profile $profileId; preserving file" }
                    AppDiagnostics.recordError("LibraryStorage", "I/O error reading library for profile $profileId", err)
                    null
                } catch (err: Throwable) {
                    if (err is Error) {
                        AppDiagnostics.recordError("LibraryStorage", "Error reading library for profile $profileId", err)
                        return@synchronized null
                    }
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
                AppDiagnostics.recordError("LibraryStorage", "Failed to save library payload for profile $profileId", err)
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
                } catch (err: SerializationException) {
                    log.w(err) { "Discarding corrupt library file for profile $profileId" }
                    AppDiagnostics.recordError("LibraryStorage", "Corrupt library JSON for profile $profileId; resetting", err)
                    runCatching { file.delete() }
                    StoredLibraryPayload()
                } catch (err: IllegalArgumentException) {
                    log.w(err) { "Discarding malformed library file for profile $profileId" }
                    AppDiagnostics.recordError("LibraryStorage", "Malformed library JSON for profile $profileId; resetting", err)
                    runCatching { file.delete() }
                    StoredLibraryPayload()
                } catch (oom: OutOfMemoryError) {
                    // Never delete the library file on OOM.
                    log.e(oom) { "OutOfMemoryError loading library file for profile $profileId (${file.length()} bytes); preserving file" }
                    AppDiagnostics.recordError(
                        "LibraryStorage",
                        "Out of memory loading library for profile $profileId (${file.length() / 1024} KB)",
                        oom,
                    )
                    StoredLibraryPayload()
                } catch (err: IOException) {
                    log.w(err) { "I/O error loading library file for profile $profileId; preserving file" }
                    AppDiagnostics.recordError("LibraryStorage", "I/O error loading library for profile $profileId", err)
                    StoredLibraryPayload()
                } catch (err: Throwable) {
                    log.w(err) { "Unexpected error loading library file for profile $profileId; preserving file" }
                    AppDiagnostics.recordError("LibraryStorage", "Failed to load library for profile $profileId", err)
                    StoredLibraryPayload()
                }
            }
        }

        val ctx = appContext
        if (dir != null && ctx != null) {
            val xmlFile = legacyPrefsFile(ctx)
            if (xmlFile.isFile && runCatching { xmlFile.length() }.getOrDefault(0L) > MAX_LEGACY_PREFS_BYTES) {
                streamMigrateOversizedLegacyXmlLocked(xmlFile)
                val migratedFile = profileFile(dir, profileId)
                if (migratedFile.isFile) {
                    return@synchronized runCatching {
                        BufferedInputStream(FileInputStream(migratedFile), STREAM_BUFFER_BYTES).use { stream ->
                            LibraryStoragePayloadCodec.json.decodeFromStream(
                                StoredLibraryPayload.serializer(),
                                stream,
                            )
                        }
                    }.getOrDefault(StoredLibraryPayload())
                }
                return@synchronized StoredLibraryPayload()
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
            AppDiagnostics.recordError("LibraryStorage", "Failed to save library for profile $profileId", err)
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
        // Guard against oversized legacy SharedPreferences XML that would OOM SharedPreferencesImpl-load off-thread.
        // Instead of deleting user data, stream-migrate every profile directly to profile_X.json via XmlPullParser!
        val xmlBytes = runCatching { xmlFile.length() }.getOrDefault(0L)
        if (xmlBytes > MAX_LEGACY_PREFS_BYTES) {
            streamMigrateOversizedLegacyXmlLocked(xmlFile)
            return null
        }
        return try {
            ctx.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).also {
                legacyPreferences = it
            }
        } catch (err: Throwable) {
            log.w(err) { "Failed to open legacy library SharedPreferences; attempting streaming XML migration" }
            AppDiagnostics.recordError("LibraryStorage", "Failed to open legacy library SharedPreferences", err)
            if (!streamMigrateOversizedLegacyXmlLocked(xmlFile)) {
                deleteLegacyPreferencesLocked(ctx)
            }
            null
        }
    }

    /**
     * Stream-parses an oversized legacy `nuvio_library.xml` using [XmlPullParser] directly from
     * [FileInputStream] without ever touching `SharedPreferencesImpl` (which loads the full DOM
     * into memory and pins it forever in `sSharedPrefsCache`). Migrates each `library_payload_<id>`
     * entry to `profile_<id>.json` one at a time, and deletes the legacy XML only after all found
     * profiles have been safely persisted.
     */
    private fun streamMigrateOversizedLegacyXmlLocked(xmlFile: File): Boolean {
        val dir = rootDir ?: return false
        var migratedProfiles = 0
        var sawWriteFailure = false
        try {
            BufferedInputStream(FileInputStream(xmlFile), STREAM_BUFFER_BYTES).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "string") {
                        val nameAttr = parser.getAttributeValue(null, "name").orEmpty()
                        if (nameAttr.startsWith("library_payload_")) {
                            val profileId = nameAttr.removePrefix("library_payload_").toIntOrNull()
                            val rawText = runCatching { parser.nextText() }.getOrNull()?.trim().orEmpty()
                            if (profileId != null && rawText.isNotEmpty()) {
                                val targetFile = profileFile(dir, profileId)
                                if (!targetFile.isFile) {
                                    val decoded = LibraryStoragePayloadCodec.decode(rawText)
                                    if (writeStoredPayloadLocked(dir, profileId, decoded)) {
                                        migratedProfiles++
                                    } else {
                                        sawWriteFailure = true
                                    }
                                }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            if (!sawWriteFailure) {
                log.i { "Stream-migrated $migratedProfiles profile(s) from oversized legacy nuvio_library.xml (${xmlFile.length() / 1024} KB)" }
                runCatching { xmlFile.delete() }
                runCatching { File(xmlFile.parentFile, "$preferencesName.xml.bak").delete() }
                return true
            }
        } catch (oom: OutOfMemoryError) {
            // Preserve the legacy XML so no user data is lost on transient memory pressure.
            log.e(oom) { "OutOfMemoryError stream-migrating legacy nuvio_library.xml (${xmlFile.length() / 1024} KB); preserving file" }
            AppDiagnostics.recordError("LibraryStorage", "OOM stream-migrating legacy library XML", oom)
        } catch (err: Throwable) {
            log.w(err) { "Failed stream-migrating legacy nuvio_library.xml" }
            AppDiagnostics.recordError("LibraryStorage", "Failed stream-migrating legacy library XML", err)
        }
        return false
    }

    private fun loadAndMigrateLegacyRaw(profileId: Int): String? {
        val dir = rootDir
        val ctx = appContext
        if (ctx != null && dir != null) {
            val xmlFile = legacyPrefsFile(ctx)
            if (xmlFile.isFile && runCatching { xmlFile.length() }.getOrDefault(0L) > MAX_LEGACY_PREFS_BYTES) {
                streamMigrateOversizedLegacyXmlLocked(xmlFile)
                val migratedFile = profileFile(dir, profileId)
                if (migratedFile.isFile) {
                    return runCatching { migratedFile.readText(Charsets.UTF_8) }.getOrNull()
                }
                return null
            }
        }
        val prefs = openLegacyPreferencesIfPresent() ?: return null
        val key = payloadKey(profileId)
        return try {
            if (!prefs.contains(key)) return null
            prefs.getString(key, null)
        } catch (err: Throwable) {
            log.w(err) { "Failed to read legacy library SharedPreferences for profile $profileId; removing broken legacy store" }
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
