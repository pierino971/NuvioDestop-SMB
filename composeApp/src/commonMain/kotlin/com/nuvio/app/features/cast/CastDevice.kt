package com.nuvio.app.features.cast

import kotlinx.serialization.Serializable

/** Supported receiver casting protocols. */
@Serializable
enum class CastProtocol {
    Chromecast,
    Dlna,
}

/** Discovered or manually added cast target on the local network. */
@Serializable
data class CastDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val protocol: CastProtocol,
    val modelName: String? = null,
    val controlUrl: String? = null,
    val renderingControlUrl: String? = null,
    val serviceType: String? = null,
)

/** Subtitle track offered alongside a cast media item. */
@Serializable
data class CastSubtitleTrack(
    val id: String,
    val label: String,
    val language: String? = null,
    val url: String,
)

/** Media metadata and stream source passed to [CastSessionManager.castMedia]. */
@Serializable
data class CastMediaRequest(
    val sourceUrl: String,
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val contentType: String? = null,
    val sourceHeaders: Map<String, String> = emptyMap(),
    val startPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val subtitles: List<CastSubtitleTrack> = emptyList(),
    val activeSubtitleId: String? = null,
    val localPlaybackOwnerKey: String? = null,
)

/** Remote receiver transport state. */
@Serializable
enum class CastPlaybackStatus {
    Idle,
    Buffering,
    Playing,
    Paused,
    Stopped,
    Error,
}

/** Current playback telemetry reported by the connected receiver. */
@Serializable
data class CastPlaybackState(
    val status: CastPlaybackStatus = CastPlaybackStatus.Idle,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 1f,
    val isMuted: Boolean = false,
    val activeSubtitleId: String? = null,
    val errorMessage: String? = null,
)

/** Aggregate session and device discovery state exposed to the UI. */
data class CastSessionState(
    val devices: List<CastDevice> = emptyList(),
    val isScanning: Boolean = false,
    val connectedDevice: CastDevice? = null,
    val isConnecting: Boolean = false,
    val activeMedia: CastMediaRequest? = null,
    val playback: CastPlaybackState = CastPlaybackState(),
    val errorMessage: String? = null,
)
