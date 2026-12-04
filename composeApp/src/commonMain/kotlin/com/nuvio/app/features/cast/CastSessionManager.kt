package com.nuvio.app.features.cast

import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.servers.ServerPlayback
import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates Chromecast & DLNA sender discovery, media casting (direct fast-path vs LAN relay),
 * transport commands, and status polling across Player and app-wide MiniBar UI.
 */
object CastSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(CastSessionState())
    val state: StateFlow<CastSessionState> = _state.asStateFlow()

    private val discoveredDevices = linkedMapOf<String, CastDevice>()
    private val manualDevices = linkedMapOf<String, CastDevice>()
    private var discoveryHandle: CastDiscoveryHandle? = null
    private var discoveryAutoStopJob: Job? = null

    private var castV2Client: CastV2Client? = null
    private var dlnaClient: DlnaClient? = null
    private var mediaRelay: CastMediaRelay? = null
    private var pollJob: Job? = null
    private var ownedLocalSourceUrl: String? = null
    private var preMuteVolume: Float = 1f

    val isCastingActive: Boolean
        get() = _state.value.connectedDevice != null

    fun ownsPlaybackSource(sourceUrl: String?): Boolean {
        val owned = ownedLocalSourceUrl ?: return false
        return !sourceUrl.isNullOrBlank() && owned == sourceUrl
    }

    internal fun requiresMediaRelay(request: CastMediaRequest): Boolean {
        if (request.sourceHeaders.isNotEmpty()) return true
        val url = request.sourceUrl.trim()
        if (url.startsWith("file:", ignoreCase = true) || url.startsWith("/")) return true
        val host = extractHost(url)
        if (host.equals("localhost", ignoreCase = true) ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "[::1]" ||
            host == "0.0.0.0"
        ) {
            return true
        }
        if (host.isNotBlank() && TailscaleRepository.isTailscaleHost(host)) return true
        return false
    }

    fun startScanning(durationMs: Long = 18_000L) {
        if (!isCastingUiAvailable()) return
        stopScanningInternal()
        _state.update { it.copy(isScanning = true, errorMessage = null) }
        discoveryHandle = startCastDiscovery { devices ->
            discoveredDevices.clear()
            devices.forEach { d -> discoveredDevices[d.id] = d }
            publishDeviceList()
        }
        discoveryAutoStopJob = scope.launch {
            delay(durationMs)
            stopScanning()
        }
    }

    fun stopScanning() {
        stopScanningInternal()
        _state.update { it.copy(isScanning = false) }
    }

    suspend fun addManualDlnaHost(hostOrUrl: String): CastDevice? {
        if (!isCastingUiAvailable()) return null
        _state.update { it.copy(errorMessage = null) }
        val resolved = resolveManualDlnaDevice(hostOrUrl)
        if (resolved == null) {
            _state.update { it.copy(errorMessage = "No DLNA renderer responded at $hostOrUrl") }
            return null
        }
        manualDevices[resolved.id] = resolved
        publishDeviceList()
        return resolved
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun castMedia(device: CastDevice, request: CastMediaRequest) {
        if (!isCastingUiAvailable()) return
        if (PartyRepository.state.value.party != null) {
            _state.update { it.copy(errorMessage = "Leave Watch Party before casting to another device.") }
            return
        }

        scope.launch {
            tearDownClients(releaseOwnedLocalSource = ownedLocalSourceUrl != null && ownedLocalSourceUrl != request.sourceUrl)
            _state.update {
                it.copy(
                    isConnecting = true,
                    errorMessage = null,
                    activeMedia = request,
                )
            }

            val needsRelayForVideo = requiresMediaRelay(request)
            val needsRelayForSubs = request.subtitles.isNotEmpty()
            var relay: CastMediaRelay? = null
            var effectiveMediaUrl = request.sourceUrl
            var effectiveSubtitles = request.subtitles

            if (needsRelayForVideo || needsRelayForSubs) {
                relay = createCastMediaRelay()
                if (relay != null) {
                    runCatching { relay.start(device.host) }.onFailure { err ->
                        _state.update {
                            it.copy(
                                isConnecting = false,
                                errorMessage = err.message ?: "Unable to start local cast media relay",
                            )
                        }
                        runCatching { relay.stop() }
                        return@launch
                    }
                    if (needsRelayForVideo) {
                        effectiveMediaUrl = relay.registerPrimaryMedia(
                            sourceUrl = request.sourceUrl,
                            sourceHeaders = request.sourceHeaders,
                            contentType = request.contentType,
                        )
                    }
                    effectiveSubtitles = request.subtitles.map { sub ->
                        sub.copy(
                            url = relay.registerSubtitle(
                                subtitleId = sub.id,
                                sourceUrl = sub.url,
                                sourceHeaders = request.sourceHeaders,
                            ),
                        )
                    }
                } else if (needsRelayForVideo) {
                    _state.update {
                        it.copy(
                            isConnecting = false,
                            errorMessage = "This stream requires the local cast relay, which is unavailable on this platform.",
                        )
                    }
                    return@launch
                }
            }

            mediaRelay = relay
            ownedLocalSourceUrl = request.localPlaybackOwnerKey ?: request.sourceUrl
            val mime = request.contentType?.takeIf { it.isNotBlank() } ?: inferContentType(effectiveMediaUrl)

            when (device.protocol) {
                CastProtocol.Chromecast -> {
                    val client = CastV2Client(
                        device = device,
                        onPlaybackUpdated = { playback ->
                            _state.update { state ->
                                state.copy(
                                    playback = playback,
                                    activeMedia = if (playback.durationMs > 0L && state.activeMedia != null) {
                                        state.activeMedia.copy(durationMs = playback.durationMs)
                                    } else state.activeMedia,
                                )
                            }
                        },
                        onDisconnected = { reason ->
                            scope.launch {
                                handleUnexpectedDisconnect(reason)
                            }
                        },
                    )
                    castV2Client = client
                    val connectRes = client.connectAndLaunch()
                    if (connectRes.isFailure) {
                        tearDownClients(releaseOwnedLocalSource = false)
                        _state.update {
                            it.copy(
                                isConnecting = false,
                                connectedDevice = null,
                                errorMessage = connectRes.exceptionOrNull()?.message ?: "Failed to connect to Chromecast",
                            )
                        }
                        return@launch
                    }
                    val loadRes = client.loadMedia(
                        mediaUrl = effectiveMediaUrl,
                        title = request.title,
                        subtitle = request.subtitle,
                        posterUrl = request.posterUrl,
                        contentType = mime,
                        startPositionMs = request.startPositionMs,
                        autoplay = true,
                        subtitles = effectiveSubtitles,
                        activeSubtitleId = request.activeSubtitleId,
                    )
                    if (loadRes.isFailure) {
                        tearDownClients(releaseOwnedLocalSource = false)
                        _state.update {
                            it.copy(
                                isConnecting = false,
                                connectedDevice = null,
                                errorMessage = loadRes.exceptionOrNull()?.message ?: "Chromecast failed to load media",
                            )
                        }
                        return@launch
                    }
                }

                CastProtocol.Dlna -> {
                    val client = DlnaClient(device)
                    dlnaClient = client
                    val subtitleUrl = request.activeSubtitleId?.let { activeId ->
                        effectiveSubtitles.firstOrNull { it.id == activeId }?.url
                    } ?: effectiveSubtitles.firstOrNull()?.url
                    val res = client.loadAndPlay(
                        mediaUrl = effectiveMediaUrl,
                        title = request.title,
                        contentType = mime,
                        posterUrl = request.posterUrl,
                        subtitleUrl = subtitleUrl,
                        startPositionMs = request.startPositionMs,
                    )
                    if (res.isFailure) {
                        tearDownClients(releaseOwnedLocalSource = false)
                        _state.update {
                            it.copy(
                                isConnecting = false,
                                connectedDevice = null,
                                errorMessage = res.exceptionOrNull()?.message ?: "Failed to start DLNA playback",
                            )
                        }
                        return@launch
                    }
                }
            }

            _state.update {
                it.copy(
                    connectedDevice = device,
                    isConnecting = false,
                    activeMedia = request,
                    playback = it.playback.copy(
                        status = CastPlaybackStatus.Buffering,
                        positionMs = request.startPositionMs,
                        durationMs = request.durationMs,
                        activeSubtitleId = request.activeSubtitleId,
                        errorMessage = null,
                    ),
                    errorMessage = null,
                )
            }
            onCastSessionStateChanged(true, request.title, device.name)
            startPolling()
        }
    }

    fun play() {
        scope.launch {
            castV2Client?.play()
            dlnaClient?.play()
            _state.update { it.copy(playback = it.playback.copy(status = CastPlaybackStatus.Playing)) }
        }
    }

    fun pause() {
        scope.launch {
            castV2Client?.pause()
            dlnaClient?.pause()
            _state.update { it.copy(playback = it.playback.copy(status = CastPlaybackStatus.Paused)) }
        }
    }

    fun togglePlayPause() {
        val status = _state.value.playback.status
        if (status == CastPlaybackStatus.Playing || status == CastPlaybackStatus.Buffering) {
            pause()
        } else {
            play()
        }
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        _state.update { it.copy(playback = it.playback.copy(positionMs = target)) }
        scope.launch {
            castV2Client?.seekTo(target)
            dlnaClient?.seekTo(target)
        }
    }

    fun seekBy(deltaMs: Long) {
        val current = _state.value.playback.positionMs
        val duration = _state.value.playback.durationMs
        val rawTarget = (current + deltaMs).coerceAtLeast(0L)
        val clamped = if (duration > 0L) rawTarget.coerceAtMost(duration) else rawTarget
        seekTo(clamped)
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped > 0f) preMuteVolume = clamped
        _state.update { it.copy(playback = it.playback.copy(volume = clamped, isMuted = clamped <= 0.01f)) }
        scope.launch {
            castV2Client?.setVolume(clamped)
            dlnaClient?.setVolume(clamped)
        }
    }

    fun toggleMute() {
        val currentlyMuted = _state.value.playback.isMuted
        val newMuted = !currentlyMuted
        val targetVol = if (newMuted) 0f else preMuteVolume.coerceAtLeast(0.25f)
        _state.update { it.copy(playback = it.playback.copy(isMuted = newMuted, volume = targetVol)) }
        scope.launch {
            castV2Client?.setMuted(newMuted)
            dlnaClient?.setMuted(newMuted)
        }
    }

    fun selectSubtitle(subtitleId: String?) {
        _state.update {
            it.copy(
                playback = it.playback.copy(activeSubtitleId = subtitleId),
                activeMedia = it.activeMedia?.copy(activeSubtitleId = subtitleId),
            )
        }
        scope.launch {
            castV2Client?.setActiveSubtitle(subtitleId)
            // Note: DLNA AVTransport does not standardize runtime subtitle switching without SetAVTransportURI reload.
        }
    }

    fun stopCasting() {
        scope.launch {
            runCatching { castV2Client?.stopMedia() }
            runCatching { castV2Client?.disconnect() }
            runCatching { dlnaClient?.stop() }
            tearDownClients(releaseOwnedLocalSource = true)
            _state.update {
                it.copy(
                    connectedDevice = null,
                    isConnecting = false,
                    activeMedia = null,
                    playback = CastPlaybackState(),
                    errorMessage = null,
                )
            }
            onCastSessionStateChanged(false, null, null)
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && _state.value.connectedDevice != null) {
                delay(1_000L)
                castV2Client?.let { client ->
                    client.refreshStatus()
                }
                dlnaClient?.let { client ->
                    val prev = _state.value.playback
                    client.pollPlaybackState(prev).onSuccess { updated ->
                        _state.update { state ->
                            state.copy(
                                playback = updated,
                                activeMedia = if (updated.durationMs > 0L && state.activeMedia != null) {
                                    state.activeMedia.copy(durationMs = updated.durationMs)
                                } else state.activeMedia,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleUnexpectedDisconnect(reason: String?) {
        tearDownClients(releaseOwnedLocalSource = true)
        _state.update {
            it.copy(
                connectedDevice = null,
                isConnecting = false,
                activeMedia = null,
                playback = CastPlaybackState(),
                errorMessage = reason,
            )
        }
        onCastSessionStateChanged(false, null, null)
    }

    private fun tearDownClients(releaseOwnedLocalSource: Boolean) {
        pollJob?.cancel()
        pollJob = null
        castV2Client?.closeNow()
        castV2Client = null
        dlnaClient = null
        runCatching { mediaRelay?.stop() }
        mediaRelay = null
        if (releaseOwnedLocalSource) {
            ownedLocalSourceUrl?.let { url ->
                runCatching { ServerPlayback.stop(url) }
            }
            ownedLocalSourceUrl = null
        }
    }

    private fun stopScanningInternal() {
        discoveryAutoStopJob?.cancel()
        discoveryAutoStopJob = null
        runCatching { discoveryHandle?.stop() }
        discoveryHandle = null
    }

    private fun publishDeviceList() {
        val merged = linkedMapOf<String, CastDevice>()
        discoveredDevices.values.forEach { merged[it.id] = it }
        manualDevices.values.forEach { merged[it.id] = it }
        val sorted = merged.values.sortedWith(
            compareBy<CastDevice> { it.protocol.ordinal }.thenBy { it.name.lowercase() },
        )
        _state.update { it.copy(devices = sorted) }
    }

    private fun extractHost(url: String): String =
        runCatching { Url(url).host }.getOrNull().orEmpty()

    private fun inferContentType(url: String): String {
        val clean = url.substringBefore('?').lowercase()
        return when {
            clean.endsWith(".m3u8") -> "application/x-mpegurl"
            clean.endsWith(".mkv") -> "video/x-matroska"
            clean.endsWith(".webm") -> "video/webm"
            else -> "video/mp4"
        }
    }
}
