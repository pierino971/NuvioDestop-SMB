package com.nuvio.app.features.servers.tailscale

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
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

object TailscaleRepository {
    private val log = Logger.withTag("TailscaleRepository")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _uiState = MutableStateFlow(
        TailscaleUiState(
            isSupported = TailscalePlatformBridge.isSupported,
            state = if (TailscalePlatformBridge.isSupported) {
                TailscaleConnectionState.STOPPED
            } else {
                TailscaleConnectionState.UNAVAILABLE
            },
        ),
    )
    val uiState: StateFlow<TailscaleUiState> = _uiState.asStateFlow()

    private var client: TailscaleBridgeClient? = null
    private var activeEndpoint: TailscaleBridgeEndpoint? = null
    private var pollJob: Job? = null

    fun restoreIfEnabled() {
        if (!TailscalePlatformBridge.isSupported) return
        if (!TailscaleStorage.readAutoConnect()) return
        scope.launch { connect() }
    }

    suspend fun connect(): TailscaleUiState {
        if (!TailscalePlatformBridge.isSupported) {
            return _uiState.value
        }
        _uiState.update {
            it.copy(
                isSupported = true,
                state = TailscaleConnectionState.STARTING,
                errorMessage = null,
            )
        }
        return try {
            val bridgeClient = ensureClient()
            TailscaleStorage.writeAutoConnect(true)
            val dto = bridgeClient.start(TailscalePlatformBridge.defaultHostname())
            applySnapshot(dto)
            ensurePolling()
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            log.w(error) { "Failed to start built-in Tailscale" }
            // Drop cached client so a subsequent retry can respawn the sidecar if it exited or was blocked.
            client = null
            activeEndpoint = null
            val next = TailscaleUiState(
                isSupported = true,
                state = TailscaleConnectionState.ERROR,
                errorMessage = error.message,
            )
            _uiState.value = next
            next
        }
    }

    suspend fun disconnect(): TailscaleUiState {
        TailscaleStorage.writeAutoConnect(false)
        stopPolling()
        val bridgeClient = client ?: return stoppedState().also { _uiState.value = it }
        return try {
            val dto = bridgeClient.stop()
            applySnapshot(dto)
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            stoppedState().also { _uiState.value = it }
        }
    }

    suspend fun logout(): TailscaleUiState {
        TailscaleStorage.writeAutoConnect(false)
        stopPolling()
        val bridgeClient = ensureClientOrNull() ?: return stoppedState().also { _uiState.value = it }
        return try {
            val dto = bridgeClient.logout()
            applySnapshot(dto)
            _uiState.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            log.w(error) { "Failed to logout of built-in Tailscale" }
            stoppedState().also { _uiState.value = it }
        }
    }

    fun shutdown() {
        stopPolling()
        client = null
        activeEndpoint = null
        TailscalePlatformBridge.shutdown()
    }

    fun activeSocksEndpoint(): Pair<Int, String>? {
        val current = _uiState.value
        val endpoint = activeEndpoint ?: return null
        if (current.state != TailscaleConnectionState.CONNECTED) return null
        val port = current.socksPort?.takeIf { it > 0 } ?: endpoint.socksPort
        if (port <= 0 || endpoint.authToken.isBlank()) return null
        return port to endpoint.authToken
    }

    fun isTailscaleHost(host: String): Boolean =
        isTailscaleHost(host, _uiState.value.peers)

    private suspend fun ensureClient(): TailscaleBridgeClient {
        val endpoint = TailscalePlatformBridge.ensureStarted()
        val existing = client
        if (existing != null && activeEndpoint == endpoint) {
            return existing
        }
        activeEndpoint = endpoint
        return TailscaleBridgeClient(endpoint).also { client = it }
    }

    private suspend fun ensureClientOrNull(): TailscaleBridgeClient? =
        runCatching { ensureClient() }.getOrNull()

    private fun ensurePolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                val bridgeClient = client ?: break
                runCatching { bridgeClient.status() }
                    .onSuccess { applySnapshot(it) }
                delay(if (_uiState.value.state == TailscaleConnectionState.CONNECTED) 5_000L else 1_500L)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun applySnapshot(dto: BridgeStatusDto) {
        val mappedState = when (dto.state) {
            "connected" -> TailscaleConnectionState.CONNECTED
            "needs_login" -> TailscaleConnectionState.NEEDS_LOGIN
            "starting" -> TailscaleConnectionState.STARTING
            "error" -> TailscaleConnectionState.ERROR
            else -> TailscaleConnectionState.STOPPED
        }
        _uiState.value = TailscaleUiState(
            isSupported = TailscalePlatformBridge.isSupported,
            state = mappedState,
            authUrl = dto.authUrl?.takeIf { it.isNotBlank() },
            selfIp = dto.selfIp?.takeIf { it.isNotBlank() },
            hostname = dto.hostname?.takeIf { it.isNotBlank() },
            tailnetName = dto.tailnetName?.takeIf { it.isNotBlank() },
            socksPort = dto.socksPort.takeIf { it > 0 },
            peers = dto.peers,
            errorMessage = dto.error?.takeIf { it.isNotBlank() },
        )
        if (mappedState == TailscaleConnectionState.STOPPED) {
            stopPolling()
        }
    }

    private fun stoppedState() = TailscaleUiState(
        isSupported = TailscalePlatformBridge.isSupported,
        state = if (TailscalePlatformBridge.isSupported) {
            TailscaleConnectionState.STOPPED
        } else {
            TailscaleConnectionState.UNAVAILABLE
        },
    )
}
