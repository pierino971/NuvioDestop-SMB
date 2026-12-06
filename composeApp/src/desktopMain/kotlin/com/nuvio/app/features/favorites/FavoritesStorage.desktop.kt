package com.nuvio.app.features.favorites

import com.nuvio.app.core.storage.DesktopStorage

internal actual object FavoritesStorage {
    private val store = DesktopStorage.store("nuvio_favorites")

    actual fun loadPayload(profileId: Int): StoredFavoritesPayload {
        val raw = try {
            store.getString("favorites_$profileId")
        } catch (_: Throwable) {
            null
        }.orEmpty().trim()
        if (raw.isEmpty()) return StoredFavoritesPayload()
        return FavoritesPayloadCodec.decode(raw)
    }

    actual fun savePayload(profileId: Int, payload: StoredFavoritesPayload) {
        try {
            store.putString("favorites_$profileId", FavoritesPayloadCodec.encode(payload))
        } catch (_: Throwable) {
        }
    }
}
