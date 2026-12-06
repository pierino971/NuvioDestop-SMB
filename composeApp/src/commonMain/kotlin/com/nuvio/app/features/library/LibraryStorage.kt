package com.nuvio.app.features.library

internal expect object LibraryStorage {
    fun loadPayload(profileId: Int): String?
    fun savePayload(profileId: Int, payload: String)
    fun loadStoredPayload(profileId: Int): StoredLibraryPayload
    fun saveStoredPayload(profileId: Int, payload: StoredLibraryPayload)
}
