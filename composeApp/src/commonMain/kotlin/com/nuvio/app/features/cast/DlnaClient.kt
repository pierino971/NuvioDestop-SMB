package com.nuvio.app.features.cast

import com.nuvio.app.core.network.createApiHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.math.roundToInt

/**
 * Pure-Kotlin UPnP/DLNA SOAP control client (`AVTransport:1` + `RenderingControl:1`).
 */
internal class DlnaClient(
    private val device: CastDevice,
    private val httpClient: HttpClient = createApiHttpClient(),
) {
    private val avControlUrl: String
        get() = device.controlUrl?.takeIf { it.isNotBlank() }
            ?: "http://${device.host}:${device.port}/upnp/control/AVTransport1"

    private val avServiceType: String
        get() = device.serviceType?.takeIf { it.isNotBlank() } ?: DlnaXml.AV_TRANSPORT_SERVICE

    suspend fun loadAndPlay(
        mediaUrl: String,
        title: String,
        contentType: String,
        posterUrl: String?,
        subtitleUrl: String?,
        startPositionMs: Long,
    ): Result<Unit> = runCatching {
        postSoap(
            url = avControlUrl,
            serviceType = avServiceType,
            action = "SetAVTransportURI",
            envelope = DlnaXml.buildSetAvTransportUriEnvelope(
                mediaUrl = mediaUrl,
                title = title,
                contentType = contentType,
                posterUrl = posterUrl,
                subtitleUrl = subtitleUrl,
                serviceType = avServiceType,
            ),
        )
        play().getOrThrow()
        if (startPositionMs > 1_000L) {
            runCatching { seekTo(startPositionMs) }
        }
    }

    suspend fun play(): Result<Unit> = runCatching {
        postSoap(avControlUrl, avServiceType, "Play", DlnaXml.buildPlayEnvelope(avServiceType))
    }

    suspend fun pause(): Result<Unit> = runCatching {
        postSoap(avControlUrl, avServiceType, "Pause", DlnaXml.buildPauseEnvelope(avServiceType))
    }

    suspend fun stop(): Result<Unit> = runCatching {
        postSoap(avControlUrl, avServiceType, "Stop", DlnaXml.buildStopEnvelope(avServiceType))
    }

    suspend fun seekTo(positionMs: Long): Result<Unit> = runCatching {
        postSoap(avControlUrl, avServiceType, "Seek", DlnaXml.buildSeekEnvelope(positionMs, avServiceType))
    }

    suspend fun setVolume(volume: Float): Result<Unit> = runCatching {
        val rcUrl = device.renderingControlUrl ?: return@runCatching
        val volInt = (volume.coerceIn(0f, 1f) * 100f).roundToInt()
        postSoap(rcUrl, DlnaXml.RENDERING_CONTROL_SERVICE, "SetVolume", DlnaXml.buildSetVolumeEnvelope(volInt))
    }

    suspend fun setMuted(muted: Boolean): Result<Unit> = runCatching {
        val rcUrl = device.renderingControlUrl ?: return@runCatching
        postSoap(rcUrl, DlnaXml.RENDERING_CONTROL_SERVICE, "SetMute", DlnaXml.buildSetMuteEnvelope(muted))
    }

    suspend fun pollPlaybackState(previous: CastPlaybackState): Result<CastPlaybackState> = runCatching {
        val transportXml = postSoap(
            avControlUrl,
            avServiceType,
            "GetTransportInfo",
            DlnaXml.buildSimpleAvActionEnvelope("GetTransportInfo", serviceType = avServiceType),
        )
        val posXml = postSoap(
            avControlUrl,
            avServiceType,
            "GetPositionInfo",
            DlnaXml.buildSimpleAvActionEnvelope("GetPositionInfo", serviceType = avServiceType),
        )
        val transportState = DlnaXml.extractTagText(transportXml, "CurrentTransportState").orEmpty().uppercase()
        val mappedStatus = when (transportState) {
            "PLAYING" -> CastPlaybackStatus.Playing
            "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> CastPlaybackStatus.Paused
            "TRANSITIONING" -> CastPlaybackStatus.Buffering
            "STOPPED", "NO_MEDIA_PRESENT" -> CastPlaybackStatus.Stopped
            else -> previous.status
        }
        val relMs = DlnaXml.parseRelTimeMs(DlnaXml.extractTagText(posXml, "RelTime"))
        val durMs = DlnaXml.parseRelTimeMs(DlnaXml.extractTagText(posXml, "TrackDuration"))
            .takeIf { it > 0L } ?: previous.durationMs

        var volume = previous.volume
        device.renderingControlUrl?.let { rcUrl ->
            runCatching {
                val volXml = postSoap(rcUrl, DlnaXml.RENDERING_CONTROL_SERVICE, "GetVolume", DlnaXml.buildGetVolumeEnvelope())
                DlnaXml.extractTagText(volXml, "CurrentVolume")?.toIntOrNull()?.let { v ->
                    volume = (v / 100f).coerceIn(0f, 1f)
                }
            }
        }

        previous.copy(
            status = mappedStatus,
            positionMs = if (relMs > 0L || mappedStatus != CastPlaybackStatus.Playing) relMs else previous.positionMs,
            durationMs = durMs,
            volume = volume,
            errorMessage = null,
        )
    }

    private suspend fun postSoap(
        url: String,
        serviceType: String,
        action: String,
        envelope: String,
    ): String {
        val response = httpClient.post(url) {
            contentType(ContentType.Text.Xml.withParameter("charset", "utf-8"))
            header("SOAPACTION", "\"$serviceType#$action\"")
            setBody(envelope)
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val detail = DlnaXml.extractTagText(body, "errorDescription")
                ?: DlnaXml.extractTagText(body, "faultstring")
                ?: "DLNA $action failed (${response.status.value})"
            error(detail)
        }
        return body
    }
}
