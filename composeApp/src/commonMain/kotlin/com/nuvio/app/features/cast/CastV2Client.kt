package com.nuvio.app.features.cast

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Pure-Kotlin Google CastV2 sender client using [CastTlsConnection] and [CastV2Protocol].
 */
internal class CastV2Client(
    private val device: CastDevice,
    private val onPlaybackUpdated: (CastPlaybackState) -> Unit,
    private val onDisconnected: (String?) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requestMutex = Mutex()
    private var nextRequestId = 1
    private val pendingResponses = mutableMapOf<Int, CompletableDeferred<JsonObject>>()

    private var connection: CastTlsConnection? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var transportId: String? = null
    private var mediaSessionId: Long? = null
    private var activeTrackIdBySubtitleId: Map<Int, String> = emptyMap()
    private var closed = false
    private var currentState = CastPlaybackState()

    suspend fun connectAndLaunch(): Result<Unit> = runCatching {
        val tls = openCastTlsConnection(device.host, device.port.takeIf { it > 0 } ?: 8009)
        connection = tls
        startReader(tls)
        sendRaw(
            sourceId = SENDER_ID,
            destinationId = RECEIVER_ID,
            namespace = CastV2Protocol.NS_CONNECTION,
            payload = buildJsonObject {
                put("type", "CONNECT")
                put("origin", buildJsonObject {})
            },
        )
        startHeartbeat()
        val receiverStatus = sendRequest(
            destinationId = RECEIVER_ID,
            namespace = CastV2Protocol.NS_RECEIVER,
            payload = buildJsonObject {
                put("type", "LAUNCH")
                put("appId", CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID)
            },
            timeoutMs = 15_000L,
        )
        updateReceiverVolume(receiverStatus)
        val resolvedTransport = extractTransportId(receiverStatus)
            ?: error("Cast receiver did not return a media transport session")
        transportId = resolvedTransport
        sendRaw(
            sourceId = SENDER_ID,
            destinationId = resolvedTransport,
            namespace = CastV2Protocol.NS_CONNECTION,
            payload = buildJsonObject {
                put("type", "CONNECT")
                put("origin", buildJsonObject {})
            },
        )
    }

    suspend fun loadMedia(
        mediaUrl: String,
        title: String,
        subtitle: String?,
        posterUrl: String?,
        contentType: String,
        startPositionMs: Long,
        autoplay: Boolean = true,
        subtitles: List<CastSubtitleTrack> = emptyList(),
        activeSubtitleId: String? = null,
    ): Result<Unit> = runCatching {
        val target = transportId ?: error("Not connected to Cast receiver app")
        val trackMapping = linkedMapOf<Int, String>()
        var activeTrackId: Int? = null
        val tracksJson = buildJsonArray {
            subtitles.forEachIndexed { idx, track ->
                val numericId = idx + 1
                trackMapping[numericId] = track.id
                if (track.id == activeSubtitleId) activeTrackId = numericId
                add(
                    buildJsonObject {
                        put("trackId", numericId)
                        put("type", "TEXT")
                        put("trackContentId", track.url)
                        put("trackContentType", "text/vtt")
                        put("name", track.label)
                        put("subtype", "SUBTITLES")
                        track.language?.takeIf { it.isNotBlank() }?.let { put("language", it) }
                    },
                )
            }
        }
        activeTrackIdBySubtitleId = trackMapping

        val response = sendRequest(
            destinationId = target,
            namespace = CastV2Protocol.NS_MEDIA,
            payload = buildJsonObject {
                put("type", "LOAD")
                put("autoplay", autoplay)
                put("currentTime", (startPositionMs.coerceAtLeast(0L) / 1000.0))
                if (subtitles.isNotEmpty()) {
                    put("activeTrackIds", buildJsonArray {
                        activeTrackId?.let { add(JsonPrimitive(it)) }
                    })
                }
                put("media", buildJsonObject {
                    put("contentId", mediaUrl)
                    put("contentType", contentType)
                    put("streamType", "BUFFERED")
                    if (subtitles.isNotEmpty()) {
                        put("tracks", tracksJson)
                    }
                    put("metadata", buildJsonObject {
                        put("metadataType", 1)
                        put("title", title)
                        subtitle?.takeIf { it.isNotBlank() }?.let { put("subtitle", it) }
                        posterUrl?.takeIf { it.isNotBlank() }?.let { poster ->
                            put("images", buildJsonArray {
                                add(buildJsonObject { put("url", poster) })
                            })
                        }
                    })
                })
            },
            timeoutMs = 15_000L,
        )
        handleMediaStatusObject(response)
    }

    suspend fun play(): Result<Unit> = sendMediaCommand("PLAY")
    suspend fun pause(): Result<Unit> = sendMediaCommand("PAUSE")
    suspend fun stopMedia(): Result<Unit> = sendMediaCommand("STOP")

    suspend fun seekTo(positionMs: Long): Result<Unit> = sendMediaCommand("SEEK") {
        put("currentTime", positionMs.coerceAtLeast(0L) / 1000.0)
    }

    suspend fun setActiveSubtitle(subtitleId: String?): Result<Unit> = sendMediaCommand("EDIT_TRACKS_INFO") {
        val trackId = activeTrackIdBySubtitleId.entries.firstOrNull { it.value == subtitleId }?.key
        put("activeTrackIds", buildJsonArray {
            if (trackId != null) add(JsonPrimitive(trackId))
        })
    }

    suspend fun setVolume(volume: Float): Result<Unit> = runCatching {
        val clamped = volume.coerceIn(0f, 1f).toDouble()
        val status = sendRequest(
            destinationId = RECEIVER_ID,
            namespace = CastV2Protocol.NS_RECEIVER,
            payload = buildJsonObject {
                put("type", "SET_VOLUME")
                put("volume", buildJsonObject { put("level", clamped) })
            },
        )
        updateReceiverVolume(status)
    }

    suspend fun setMuted(muted: Boolean): Result<Unit> = runCatching {
        val status = sendRequest(
            destinationId = RECEIVER_ID,
            namespace = CastV2Protocol.NS_RECEIVER,
            payload = buildJsonObject {
                put("type", "SET_VOLUME")
                put("volume", buildJsonObject { put("muted", muted) })
            },
        )
        updateReceiverVolume(status)
    }

    suspend fun refreshStatus(): Result<Unit> = runCatching {
        val target = transportId ?: return@runCatching
        val status = sendRequest(
            destinationId = target,
            namespace = CastV2Protocol.NS_MEDIA,
            payload = buildJsonObject { put("type", "GET_STATUS") },
            timeoutMs = 5_000L,
        )
        handleMediaStatusObject(status)
    }

    suspend fun disconnect() {
        closed = true
        runCatching {
            val target = transportId
            if (target != null) {
                sendRaw(
                    sourceId = SENDER_ID,
                    destinationId = target,
                    namespace = CastV2Protocol.NS_CONNECTION,
                    payload = buildJsonObject { put("type", "CLOSE") },
                )
            }
            sendRaw(
                sourceId = SENDER_ID,
                destinationId = RECEIVER_ID,
                namespace = CastV2Protocol.NS_CONNECTION,
                payload = buildJsonObject { put("type", "CLOSE") },
            )
        }
        closeNow()
    }

    fun closeNow() {
        closed = true
        heartbeatJob?.cancel()
        readerJob?.cancel()
        val pending = synchronizedCancelList()
        pending.forEach { it.cancel() }
        runCatching { connection?.close() }
        connection = null
        scope.cancel()
    }

    private fun synchronizedCancelList(): List<CompletableDeferred<JsonObject>> {
        val list = pendingResponses.values.toList()
        pendingResponses.clear()
        return list
    }

    private suspend fun sendMediaCommand(
        type: String,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): Result<Unit> = runCatching {
        val target = transportId ?: error("Cast transport not connected")
        val sessionId = mediaSessionId
        val response = sendRequest(
            destinationId = target,
            namespace = CastV2Protocol.NS_MEDIA,
            payload = buildJsonObject {
                put("type", type)
                if (sessionId != null) put("mediaSessionId", sessionId)
                extra()
            },
        )
        handleMediaStatusObject(response)
    }

    private suspend fun sendRequest(
        destinationId: String,
        namespace: String,
        payload: JsonObject,
        timeoutMs: Long = 8_000L,
    ): JsonObject {
        val deferred = CompletableDeferred<JsonObject>()
        val reqId = requestMutex.withLock {
            val id = nextRequestId++
            pendingResponses[id] = deferred
            id
        }
        val enriched = buildJsonObject {
            payload.forEach { (k, v) -> put(k, v) }
            put("requestId", reqId)
        }
        return try {
            sendRaw(SENDER_ID, destinationId, namespace, enriched)
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            requestMutex.withLock {
                pendingResponses.remove(reqId)
            }
        }
    }

    private suspend fun sendRaw(
        sourceId: String,
        destinationId: String,
        namespace: String,
        payload: JsonObject,
    ) {
        val tls = connection ?: error("Cast TLS connection closed")
        val body = CastV2Protocol.encodeMessage(
            CastV2Protocol.CastMessage(
                sourceId = sourceId,
                destinationId = destinationId,
                namespace = namespace,
                payloadType = CastV2Protocol.PAYLOAD_TYPE_STRING,
                payloadUtf8 = payload.toString(),
            ),
        )
        tls.writeFrame(body)
    }

    private fun startReader(tls: CastTlsConnection) {
        readerJob = scope.launch {
            try {
                while (isActive && !closed) {
                    val payload = tls.readFrame()
                    val msg = CastV2Protocol.decodeMessage(payload)
                    handleIncomingMessage(msg)
                }
            } catch (e: Throwable) {
                if (e !is CancellationException && !closed) {
                    closeNow()
                    onDisconnected(e.message ?: "Cast connection lost")
                }
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob = scope.launch {
            while (isActive && !closed) {
                delay(5_000L)
                runCatching {
                    sendRaw(
                        sourceId = SENDER_ID,
                        destinationId = RECEIVER_ID,
                        namespace = CastV2Protocol.NS_HEARTBEAT,
                        payload = buildJsonObject { put("type", "PING") },
                    )
                }.onFailure {
                    if (!closed) {
                        closeNow()
                        onDisconnected("Cast heartbeat timeout")
                    }
                }
            }
        }
    }

    private suspend fun handleIncomingMessage(msg: CastV2Protocol.CastMessage) {
        val text = msg.payloadUtf8 ?: return
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.content.orEmpty()

        if (msg.namespace == CastV2Protocol.NS_HEARTBEAT && type == "PING") {
            runCatching {
                sendRaw(
                    sourceId = SENDER_ID,
                    destinationId = msg.sourceId.ifBlank { RECEIVER_ID },
                    namespace = CastV2Protocol.NS_HEARTBEAT,
                    payload = buildJsonObject { put("type", "PONG") },
                )
            }
            return
        }

        if (msg.namespace == CastV2Protocol.NS_CONNECTION && type == "CLOSE") {
            if (!closed && (msg.sourceId == RECEIVER_ID || msg.sourceId == transportId)) {
                closeNow()
                onDisconnected("Cast receiver disconnected")
            }
            return
        }

        val reqId = obj["requestId"]?.jsonPrimitive?.intOrNull
        if (reqId != null && reqId > 0) {
            requestMutex.withLock { pendingResponses.remove(reqId) }?.complete(obj)
        }

        when (type) {
            "MEDIA_STATUS" -> handleMediaStatusObject(obj)
            "RECEIVER_STATUS" -> updateReceiverVolume(obj)
            "LOAD_FAILED", "INVALID_REQUEST", "LAUNCH_ERROR" -> {
                val reason = obj["reason"]?.jsonPrimitive?.content ?: type
                currentState = currentState.copy(
                    status = CastPlaybackStatus.Error,
                    errorMessage = reason,
                )
                onPlaybackUpdated(currentState)
            }
        }
    }

    private fun extractTransportId(receiverStatus: JsonObject): String? {
        val status = receiverStatus["status"] as? JsonObject ?: return null
        val apps = status["applications"] as? JsonArray ?: return null
        val firstApp = apps.firstOrNull() as? JsonObject ?: return null
        return firstApp["transportId"]?.jsonPrimitive?.content
    }

    private fun updateReceiverVolume(receiverStatus: JsonObject) {
        val volumeObj = (receiverStatus["status"] as? JsonObject)?.get("volume") as? JsonObject ?: return
        val level = volumeObj["level"]?.jsonPrimitive?.doubleOrNull?.toFloat()
        val muted = volumeObj["muted"]?.jsonPrimitive?.booleanOrNull
        if (level != null || muted != null) {
            currentState = currentState.copy(
                volume = level?.coerceIn(0f, 1f) ?: currentState.volume,
                isMuted = muted ?: currentState.isMuted,
            )
            onPlaybackUpdated(currentState)
        }
    }

    private fun handleMediaStatusObject(obj: JsonObject) {
        val statuses = obj["status"] as? JsonArray ?: return
        val first = statuses.firstOrNull() as? JsonObject ?: return
        first["mediaSessionId"]?.jsonPrimitive?.content?.toLongOrNull()?.let { mediaSessionId = it }

        val playerState = first["playerState"]?.jsonPrimitive?.content.orEmpty()
        val mappedStatus = when (playerState.uppercase()) {
            "PLAYING" -> CastPlaybackStatus.Playing
            "PAUSED" -> CastPlaybackStatus.Paused
            "BUFFERING", "LOADING" -> CastPlaybackStatus.Buffering
            "IDLE" -> if (first["idleReason"]?.jsonPrimitive?.content == "FINISHED") {
                CastPlaybackStatus.Stopped
            } else {
                CastPlaybackStatus.Idle
            }
            else -> currentState.status
        }
        val positionMs = (first["currentTime"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
            .let { (it * 1000.0).toLong().coerceAtLeast(0L) }
        val durationSec = (first["media"] as? JsonObject)
            ?.get("duration")?.jsonPrimitive?.doubleOrNull
        val durationMs = durationSec?.let { (it * 1000.0).toLong().coerceAtLeast(0L) }
            ?: currentState.durationMs

        val activeIds = (first["activeTrackIds"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.intOrNull }
            .orEmpty()
        val activeSubId = activeIds.firstOrNull()?.let { activeTrackIdBySubtitleId[it] }

        val volumeObj = first["volume"] as? JsonObject
        val volLevel = volumeObj?.get("level")?.jsonPrimitive?.doubleOrNull?.toFloat()
        val volMuted = volumeObj?.get("muted")?.jsonPrimitive?.booleanOrNull

        currentState = currentState.copy(
            status = mappedStatus,
            positionMs = positionMs,
            durationMs = durationMs,
            volume = volLevel?.coerceIn(0f, 1f) ?: currentState.volume,
            isMuted = volMuted ?: currentState.isMuted,
            activeSubtitleId = if (activeIds.isNotEmpty() || activeTrackIdBySubtitleId.isNotEmpty()) {
                activeSubId
            } else {
                currentState.activeSubtitleId
            },
            errorMessage = null,
        )
        onPlaybackUpdated(currentState)
    }

    companion object {
        private const val SENDER_ID = "sender-0"
        private const val RECEIVER_ID = "receiver-0"
    }
}
