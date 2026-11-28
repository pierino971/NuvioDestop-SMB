package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure

internal actual object SmbPlatformBackend {
    actual val isSupported: Boolean = false

    actual val discovery: SmbNetworkDiscovery = EmptySmbNetworkDiscovery

    actual val transport: SmbTransport = object : SmbTransport {
        override val isSupported: Boolean = false

        override suspend fun testConnection(location: SmbLocation, credentials: SmbCredentials): SmbConnectionCheck =
            throw ServerException(ServerFailure.UNSUPPORTED, "SMB is currently supported on Desktop")

        override suspend fun listDirectory(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
        ): List<SmbFileEntry> = throw ServerException(ServerFailure.UNSUPPORTED)

        override suspend fun readTextFile(
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            maxBytes: Int,
        ): String? = null

        override suspend fun openStreamUrl(
            connectionId: String,
            location: SmbLocation,
            credentials: SmbCredentials,
            relativePath: String,
            fileName: String,
            sizeBytes: Long?,
        ): SmbStreamHandle = throw ServerException(ServerFailure.UNSUPPORTED)

        override fun releaseStream(token: String) = Unit

        override fun releaseConnectionStreams(connectionId: String) = Unit
    }

    actual fun shutdown() = Unit
}
