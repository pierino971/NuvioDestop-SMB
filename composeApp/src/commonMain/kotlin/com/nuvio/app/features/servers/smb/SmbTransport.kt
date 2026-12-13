package com.nuvio.app.features.servers.smb

internal interface SmbTransport {
    val isSupported: Boolean

    suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck

    suspend fun listDirectory(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): List<SmbFileEntry>

    suspend fun readTextFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int = 256 * 1024,
    ): String?

    suspend fun readBinaryFile(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int = 8 * 1024 * 1024,
    ): ByteArray? = null

    suspend fun openStreamUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
        sizeBytes: Long?,
    ): SmbStreamHandle

    fun buildArtworkUrl(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): String? = null

    suspend fun listShares(
        host: String,
        port: Int = SMB_DEFAULT_PORT,
        credentials: SmbCredentials,
    ): List<SmbDiscoveredShare> = emptyList()

    fun releaseStream(token: String)

    fun releaseConnectionStreams(connectionId: String)
}

internal expect object SmbPlatformBackend {
    val isSupported: Boolean
    val transport: SmbTransport
    val discovery: SmbNetworkDiscovery
    fun shutdown()
}

internal expect object SmbIndexStorage {
    fun read(connectionId: String): String?
    fun write(connectionId: String, value: String?)
    fun readIndex(connectionId: String, json: kotlinx.serialization.json.Json): SmbConnectionIndex?
    fun writeIndex(connectionId: String, index: SmbConnectionIndex?, json: kotlinx.serialization.json.Json)
    fun readSummary(connectionId: String, json: kotlinx.serialization.json.Json): SmbIndexSummarySidecar?
    fun writeSummary(connectionId: String, sidecar: SmbIndexSummarySidecar?, json: kotlinx.serialization.json.Json)
    fun readNfoCache(connectionId: String, json: kotlinx.serialization.json.Json): Map<String, Map<String, ParsedNfoMetadata>>
    fun writeNfoCache(
        connectionId: String,
        cache: Map<String, Map<String, ParsedNfoMetadata>>?,
        json: kotlinx.serialization.json.Json,
    )
    fun clearAll()
}
