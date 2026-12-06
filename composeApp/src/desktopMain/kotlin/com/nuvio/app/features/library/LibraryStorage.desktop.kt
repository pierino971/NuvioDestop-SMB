package com.nuvio.app.features.library

import com.nuvio.app.core.storage.DesktopStorage

internal actual object LibraryStorage {
    private val store = DesktopStorage.store("nuvio_library")

    actual fun loadPayload(profileId: Int): String? =
        try {
            store.getString("library_$profileId")
        } catch (_: Throwable) {
            null
        }

    actual fun savePayload(profileId: Int, payload: String) {
        try {
            store.putString("library_$profileId", payload)
        } catch (_: Throwable) {
        }
    }

    actual fun loadStoredPayload(profileId: Int): StoredLibraryPayload {
        val raw = loadPayload(profileId).orEmpty().trim()
        if (raw.isEmpty()) return StoredLibraryPayload()
        return LibraryStoragePayloadCodec.decode(raw)
    }

    actual fun saveStoredPayload(profileId: Int, payload: StoredLibraryPayload) {
        try {
            savePayload(profileId, LibraryStoragePayloadCodec.encode(payload))
        } catch (_: Throwable) {
        }
    }
}
