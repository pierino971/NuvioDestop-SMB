package com.nuvio.app.core.sync.mariadb

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.servers.tailscale.TailscaleBridgeEndpoint
import com.nuvio.app.features.servers.tailscale.TailscalePlatformBridge
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
private data class MariaDbBridgeErrorDto(
    @SerialName("error") val error: String? = null,
    @SerialName("message") val message: String? = null,
)

internal class MariaDbBridgeClient(
    private val http: HttpClient = createApiHttpClient(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun testConnection(config: MariaDbConfig): MariaDbTestResponseDto {
        val endpoint = TailscalePlatformBridge.ensureStarted()
        return postJson(endpoint, "/v1/mariadb/test", config.toBridgeDto())
    }

    suspend fun pull(
        config: MariaDbConfig,
        profileId: Int? = null,
        categories: List<String> = emptyList(),
        sinceEpochMs: Long = 0L,
    ): MariaDbPullResponseDto {
        val endpoint = TailscalePlatformBridge.ensureStarted()
        return postJson(
            endpoint,
            "/v1/mariadb/pull",
            MariaDbPullRequestDto(
                config = config.toBridgeDto(),
                profileId = profileId,
                categories = categories,
                sinceEpochMs = sinceEpochMs,
            ),
        )
    }

    suspend fun push(
        config: MariaDbConfig,
        entities: List<MariaDbEntityDto>,
    ): MariaDbPushResponseDto {
        val endpoint = TailscalePlatformBridge.ensureStarted()
        return postJson(
            endpoint,
            "/v1/mariadb/push",
            MariaDbPushRequestDto(
                config = config.toBridgeDto(),
                entities = entities,
            ),
        )
    }

    private suspend inline fun <reified Req, reified Res> postJson(
        endpoint: TailscaleBridgeEndpoint,
        path: String,
        bodyDto: Req,
    ): Res {
        val response = http.post("${endpoint.controlBaseUrl}$path") {
            header("X-Nuvio-Bridge-Token", endpoint.authToken)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(bodyDto))
        }
        val text = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            val dto = runCatching { json.decodeFromString<MariaDbBridgeErrorDto>(text) }.getOrNull()
            val msg = dto?.error ?: dto?.message ?: text.ifBlank { "MariaDB bridge HTTP ${response.status.value}" }
            error(msg)
        }
        return json.decodeFromString(text)
    }
}
