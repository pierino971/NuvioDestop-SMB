package com.nuvio.app.features.library

import platform.Foundation.NSUserDefaults

internal actual object LibraryStorage {
    private fun payloadKey(profileId: Int) = "library_payload_$profileId"

    actual fun loadPayload(profileId: Int): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(payloadKey(profileId))

    actual fun savePayload(profileId: Int, payload: String) {
        NSUserDefaults.standardUserDefaults.setObject(payload, forKey = payloadKey(profileId))
    }

    actual fun loadStoredPayload(profileId: Int): StoredLibraryPayload {
        val raw = loadPayload(profileId).orEmpty().trim()
        if (raw.isEmpty()) return StoredLibraryPayload()
        return LibraryStoragePayloadCodec.decode(raw)
    }

    actual fun saveStoredPayload(profileId: Int, payload: StoredLibraryPayload) {
        runCatching {
            savePayload(profileId, LibraryStoragePayloadCodec.encode(payload))
        }
    }
}
