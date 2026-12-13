package com.nuvio.app.features.library

import com.nuvio.app.features.library.sync.LibrarySyncKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class StoredLibraryPayload(
    val items: List<LibraryItem> = emptyList(),
    val deltaCursorEventId: Long = 0L,
    val deltaInitialized: Boolean = false,
    val pendingUpsertKeys: List<LibrarySyncKey> = emptyList(),
    val pendingDeleteKeys: List<LibrarySyncKey> = emptyList(),
)

internal object LibraryStoragePayloadCodec {
    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun decode(payload: String): StoredLibraryPayload =
        try {
            json.decodeFromString<StoredLibraryPayload>(payload)
        } catch (err: Throwable) {
            if (err is Error) throw err
            StoredLibraryPayload()
        }

    fun toStoredPayload(snapshot: LibraryLocalSnapshot): StoredLibraryPayload =
        StoredLibraryPayload(
            items = snapshot.items.sortedByDescending(LibraryItem::savedAtEpochMs),
            deltaCursorEventId = snapshot.deltaCursorEventId,
            deltaInitialized = snapshot.deltaInitialized,
            pendingUpsertKeys = snapshot.pendingUpsertKeys,
            pendingDeleteKeys = snapshot.pendingDeleteKeys,
        )

    fun encode(payload: StoredLibraryPayload): String =
        json.encodeToString(payload)

    fun encode(snapshot: LibraryLocalSnapshot): String =
        encode(toStoredPayload(snapshot))
}
