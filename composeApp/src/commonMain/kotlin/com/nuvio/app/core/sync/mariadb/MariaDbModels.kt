package com.nuvio.app.core.sync.mariadb

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class MariaDbTlsMode(val wireValue: String, val label: String) {
    Preferred("preferred", "Preferred"),
    Required("required", "Required (Verified)"),
    SkipVerify("skip-verify", "Required (Skip Verify)"),
    Disabled("disabled", "Disabled"),
}

@Serializable
data class MariaDbConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 3306,
    val database: String = "nuvio",
    val username: String = "",
    val password: String = "",
    val tlsMode: MariaDbTlsMode = MariaDbTlsMode.Preferred,
    val useTailscale: Boolean = false,
) {
    val isConfigured: Boolean
        get() = host.isNotBlank() && database.isNotBlank() && username.isNotBlank() && port in 1..65535
}

data class MariaDbUiState(
    val isSupported: Boolean = false,
    val config: MariaDbConfig = MariaDbConfig(),
    val isTesting: Boolean = false,
    val isSyncing: Boolean = false,
    val lastTestOk: Boolean? = null,
    val lastTestVersion: String? = null,
    val lastSyncEpochMs: Long? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

@Serializable
internal data class MariaDbBridgeConfigDto(
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int,
    @SerialName("database") val database: String,
    @SerialName("username") val username: String,
    @SerialName("password") val password: String,
    @SerialName("tlsMode") val tlsMode: String = "preferred",
    @SerialName("useTailscale") val useTailscale: Boolean = false,
    @SerialName("timeoutSeconds") val timeoutSeconds: Int = 12,
)

@Serializable
internal data class MariaDbEntityDto(
    @SerialName("category") val category: String,
    @SerialName("profileId") val profileId: Int,
    @SerialName("itemKey") val itemKey: String,
    @SerialName("payloadJson") val payloadJson: String,
    @SerialName("updatedAt") val updatedAt: Long,
    @SerialName("deleted") val deleted: Boolean = false,
)

@Serializable
internal data class MariaDbTestResponseDto(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("serverVersion") val serverVersion: String? = null,
    @SerialName("database") val database: String? = null,
    @SerialName("tablesReady") val tablesReady: Boolean = false,
    @SerialName("error") val error: String? = null,
)

@Serializable
internal data class MariaDbPullRequestDto(
    @SerialName("config") val config: MariaDbBridgeConfigDto,
    @SerialName("profileId") val profileId: Int? = null,
    @SerialName("categories") val categories: List<String> = emptyList(),
    @SerialName("sinceEpochMs") val sinceEpochMs: Long = 0L,
)

@Serializable
internal data class MariaDbPullResponseDto(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("serverEpochMs") val serverEpochMs: Long = 0L,
    @SerialName("entities") val entities: List<MariaDbEntityDto> = emptyList(),
)

@Serializable
internal data class MariaDbPushRequestDto(
    @SerialName("config") val config: MariaDbBridgeConfigDto,
    @SerialName("entities") val entities: List<MariaDbEntityDto>,
)

@Serializable
internal data class MariaDbPushResponseDto(
    @SerialName("ok") val ok: Boolean = false,
    @SerialName("appliedCount") val appliedCount: Int = 0,
    @SerialName("serverEpochMs") val serverEpochMs: Long = 0L,
)

@Serializable
internal data class MariaDbAddonEntryDto(
    val manifestUrl: String,
    val name: String? = null,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
)

internal fun MariaDbConfig.toBridgeDto(): MariaDbBridgeConfigDto = MariaDbBridgeConfigDto(
    host = host.trim(),
    port = port.takeIf { it in 1..65535 } ?: 3306,
    database = database.trim(),
    username = username.trim(),
    password = password,
    tlsMode = tlsMode.wireValue,
    useTailscale = useTailscale,
    timeoutSeconds = 12,
)
