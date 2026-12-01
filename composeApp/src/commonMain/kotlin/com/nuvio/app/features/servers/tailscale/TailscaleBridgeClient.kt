package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.smb.SmbCredentials
import com.nuvio.app.features.servers.smb.SmbDiscoveredShare
import com.nuvio.app.features.servers.smb.SmbFileEntry
import com.nuvio.app.features.servers.smb.SmbLocation
import com.nuvio.app.features.servers.smb.SmbStreamHandle
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class BridgeStatusDto(
    @SerialName("state") val state: String = "stopped",
    @SerialName("authUrl") val authUrl: String? = null,
    @SerialName("selfIp") val selfIp: String? = null,
    @SerialName("hostname") val hostname: String? = null,
    @SerialName("tailnetName") val tailnetName: String? = null,
    @SerialName("socksPort") val socksPort: Int = 0,
    @SerialName("peers") val peers: List<TailscalePeer> = emptyList(),
    @SerialName("error") val error: String? = null,
    @SerialName("recentLogs") val recentLogs: List<String> = emptyList(),
)

@Serializable
private data class BridgeStartRequestDto(
    @SerialName("stateDir") val stateDir: String,
    @SerialName("hostname") val hostname: String,
)

@Serializable
internal data class BridgeSmbTargetRequestDto(
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int,
    @SerialName("share") val share: String = "",
    @SerialName("basePath") val basePath: String = "",
    @SerialName("username") val username: String = "",
    @SerialName("password") val password: String = "",
    @SerialName("domain") val domain: String = "",
    @SerialName("guest") val guest: Boolean = false,
    @SerialName("relativePath") val relativePath: String = "",
    @SerialName("maxBytes") val maxBytes: Int = 0,
    @SerialName("connectionId") val connectionId: String = "",
    @SerialName("fileName") val fileName: String = "",
)

@Serializable
internal data class BridgeSmbEntryDto(
    @SerialName("relativePath") val relativePath: String,
    @SerialName("name") val name: String,
    @SerialName("isDirectory") val isDirectory: Boolean,
    @SerialName("sizeBytes") val sizeBytes: Long,
    @SerialName("lastModifiedEpochMs") val lastModifiedEpochMs: Long,
)

@Serializable
internal data class BridgeSmbReadTextDto(
    @SerialName("found") val found: Boolean = false,
    @SerialName("content") val content: String? = null,
)

@Serializable
internal data class BridgeSmbShareDto(
    @SerialName("name") val name: String,
    @SerialName("comment") val comment: String = "",
)

@Serializable
internal data class BridgeSmbStreamDto(
    @SerialName("token") val token: String,
    @SerialName("url") val url: String,
)

@Serializable
internal data class BridgeSmbTestDto(
    @SerialName("serverName") val serverName: String = "",
)

@Serializable
private data class BridgeReleaseStreamDto(
    @SerialName("token") val token: String,
)

@Serializable
private data class BridgeReleaseConnectionDto(
    @SerialName("connectionId") val connectionId: String,
)

@Serializable
internal data class BridgeTailnetHostRegisterRequestDto(
    @SerialName("libraryPort") val libraryPort: Int,
    @SerialName("smbTarget") val smbTarget: String = "",
)

@Serializable
internal data class BridgeTailnetHostRegisterResponseDto(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("libraryServicePort") val libraryServicePort: Int = 7842,
    @SerialName("smbRelayPort") val smbRelayPort: Int = 445,
)

@Serializable
private data class BridgeErrorDto(
    @SerialName("failure") val failure: String? = null,
    @SerialName("message") val message: String? = null,
    @SerialName("error") val error: String? = null,
)

internal class TailscaleBridgeClient(
    private val endpoint: TailscaleBridgeEndpoint,
    private val http: HttpClient = createApiHttpClient(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun status(): BridgeStatusDto = getJson("/v1/status")

    suspend fun start(hostname: String): BridgeStatusDto =
        postJson("/v1/start", BridgeStartRequestDto(stateDir = endpoint.stateDir, hostname = hostname))

    suspend fun stop(): BridgeStatusDto = postEmpty("/v1/stop")

    suspend fun logout(): BridgeStatusDto = postEmpty("/v1/logout")

    suspend fun smbTest(location: SmbLocation, credentials: SmbCredentials): String {
        val res: BridgeSmbTestDto = postJson(
            "/v1/smb/test",
            targetRequest(location, credentials),
        )
        return res.serverName
    }

    suspend fun smbList(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
    ): List<SmbFileEntry> {
        val res: List<BridgeSmbEntryDto> = postJson(
            "/v1/smb/list",
            targetRequest(location, credentials, relativePath = relativePath),
        )
        return res.map { entry ->
            SmbFileEntry(
                relativePath = entry.relativePath,
                name = entry.name,
                isDirectory = entry.isDirectory,
                sizeBytes = entry.sizeBytes,
                lastModifiedEpochMs = entry.lastModifiedEpochMs,
            )
        }
    }

    suspend fun smbReadText(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        maxBytes: Int,
    ): String? {
        val res: BridgeSmbReadTextDto = postJson(
            "/v1/smb/read-text",
            targetRequest(location, credentials, relativePath = relativePath, maxBytes = maxBytes),
        )
        return if (res.found) res.content else null
    }

    suspend fun smbListShares(
        host: String,
        port: Int,
        credentials: SmbCredentials,
    ): List<SmbDiscoveredShare> {
        val res: List<BridgeSmbShareDto> = postJson(
            "/v1/smb/list-shares",
            BridgeSmbTargetRequestDto(
                host = host,
                port = port,
                username = credentials.username,
                password = credentials.password,
                domain = credentials.domain,
                guest = credentials.isGuest,
            ),
        )
        return res.map { SmbDiscoveredShare(name = it.name, comment = it.comment) }
    }

    suspend fun smbOpenStream(
        connectionId: String,
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String,
        fileName: String,
    ): SmbStreamHandle {
        val res: BridgeSmbStreamDto = postJson(
            "/v1/smb/open-stream",
            targetRequest(
                location = location,
                credentials = credentials,
                relativePath = relativePath,
                connectionId = connectionId,
                fileName = fileName,
            ),
        )
        return SmbStreamHandle(token = res.token, url = res.url)
    }

    suspend fun smbReleaseStream(token: String) {
        postJson<BridgeReleaseStreamDto, Map<String, Boolean>>(
            "/v1/smb/release-stream",
            BridgeReleaseStreamDto(token),
        )
    }

    suspend fun smbReleaseConnection(connectionId: String) {
        postJson<BridgeReleaseConnectionDto, Map<String, Boolean>>(
            "/v1/smb/release-connection",
            BridgeReleaseConnectionDto(connectionId),
        )
    }

    suspend fun registerTailnetHost(
        libraryPort: Int,
        smbTarget: String? = null,
    ): BridgeTailnetHostRegisterResponseDto = postJson(
        "/v1/tailnet-host/register",
        BridgeTailnetHostRegisterRequestDto(
            libraryPort = libraryPort,
            smbTarget = smbTarget.orEmpty(),
        ),
    )

    private fun targetRequest(
        location: SmbLocation,
        credentials: SmbCredentials,
        relativePath: String = "",
        maxBytes: Int = 0,
        connectionId: String = "",
        fileName: String = "",
    ): BridgeSmbTargetRequestDto = BridgeSmbTargetRequestDto(
        host = location.host,
        port = location.port,
        share = location.share,
        basePath = location.basePath,
        username = credentials.username,
        password = credentials.password,
        domain = credentials.domain,
        guest = credentials.isGuest,
        relativePath = relativePath,
        maxBytes = maxBytes,
        connectionId = connectionId,
        fileName = fileName,
    )

    private suspend inline fun <reified Res> getJson(path: String): Res {
        val response = http.get("${endpoint.controlBaseUrl}$path") {
            header("X-Nuvio-Bridge-Token", endpoint.authToken)
        }
        val body = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            throw mapBridgeHttpError(body)
        }
        return json.decodeFromString(body)
    }

    private suspend inline fun <reified Req, reified Res> postJson(path: String, req: Req): Res {
        val response = http.post("${endpoint.controlBaseUrl}$path") {
            header("X-Nuvio-Bridge-Token", endpoint.authToken)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(req))
        }
        val body = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            throw mapBridgeHttpError(body)
        }
        return json.decodeFromString(body)
    }

    private suspend inline fun <reified Res> postEmpty(path: String): Res {
        val response = http.post("${endpoint.controlBaseUrl}$path") {
            header("X-Nuvio-Bridge-Token", endpoint.authToken)
        }
        val body = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            throw mapBridgeHttpError(body)
        }
        return json.decodeFromString(body)
    }

    private fun mapBridgeHttpError(body: String): ServerException {
        val dto = runCatching { json.decodeFromString<BridgeErrorDto>(body) }.getOrNull()
        val failure = when (dto?.failure) {
            "AUTH_REQUIRED" -> ServerFailure.AUTH_REQUIRED
            "FORBIDDEN" -> ServerFailure.FORBIDDEN
            "NOT_FOUND" -> ServerFailure.NOT_FOUND
            "UNREACHABLE" -> ServerFailure.UNREACHABLE
            else -> ServerFailure.FAILED
        }
        return ServerException(failure, dto?.message ?: dto?.error ?: body.ifBlank { "Bridge error" })
    }
}
