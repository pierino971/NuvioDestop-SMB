package com.nuvio.app.features.favorites

internal expect object FavoritesStorage {
    fun loadPayload(profileId: Int): StoredFavoritesPayload
    fun savePayload(profileId: Int, payload: StoredFavoritesPayload)
}
