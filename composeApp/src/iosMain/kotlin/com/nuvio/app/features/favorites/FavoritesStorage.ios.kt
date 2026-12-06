package com.nuvio.app.features.favorites

import platform.Foundation.NSUserDefaults

internal actual object FavoritesStorage {
    private fun payloadKey(profileId: Int) = "favorites_payload_$profileId"

    actual fun loadPayload(profileId: Int): StoredFavoritesPayload {
        val raw = NSUserDefaults.standardUserDefaults.stringForKey(payloadKey(profileId)).orEmpty().trim()
        if (raw.isEmpty()) return StoredFavoritesPayload()
        return FavoritesPayloadCodec.decode(raw)
    }

    actual fun savePayload(profileId: Int, payload: StoredFavoritesPayload) {
        runCatching {
            NSUserDefaults.standardUserDefaults.setObject(
                FavoritesPayloadCodec.encode(payload),
                forKey = payloadKey(profileId),
            )
        }
    }
}
