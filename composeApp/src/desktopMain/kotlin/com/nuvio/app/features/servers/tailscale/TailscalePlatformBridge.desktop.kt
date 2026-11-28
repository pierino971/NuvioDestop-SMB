package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress

@Serializable
private data class DesktopLaunchInfo(
    val controlPort: Int,
    val socksPort: Int,
    val token: String,
)

internal actual object TailscalePlatformBridge {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var process: Process? = null
    private var endpoint: TailscaleBridgeEndpoint? = null
    private var shutdownHookRegistered = false

    actual val isSupported: Boolean
        get() = DesktopTailscaleBinary.resolveOrNull() != null

    actual suspend fun ensureStarted(): TailscaleBridgeEndpoint = mutex.withLock {
        val currentProcess = process
        val currentEndpoint = endpoint
        if (currentProcess != null && currentProcess.isAlive && currentEndpoint != null) {
            return@withLock currentEndpoint
        }
        withContext(Dispatchers.IO) {
            val binary = DesktopTailscaleBinary.resolveOrNull()
                ?: error("Built-in Tailscale sidecar binary is not bundled.")
            val stateDir = DesktopStorage.rootDir.resolve("tailscale").toAbsolutePath().toString()
            val started = ProcessBuilder(binary.absolutePath, "--state-dir", stateDir)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val line = BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).readLine()
                ?: run {
                    started.destroyForcibly()
                    error("Tailscale bridge exited before advertising local loopback ports.")
                }
            val info = json.decodeFromString<DesktopLaunchInfo>(line)
            val resolved = TailscaleBridgeEndpoint(
                controlBaseUrl = "http://127.0.0.1:${info.controlPort}",
                socksPort = info.socksPort,
                authToken = info.token,
                stateDir = stateDir,
            )
            process = started
            endpoint = resolved
            if (!shutdownHookRegistered) {
                shutdownHookRegistered = true
                Runtime.getRuntime().addShutdownHook(Thread(::shutdown, "nuvio-tailscale-shutdown"))
            }
            resolved
        }
    }

    actual fun shutdown() {
        val running = process
        process = null
        endpoint = null
        if (running != null) {
            runCatching { running.outputStream.close() }
            runCatching { running.destroy() }
        }
    }

    actual fun defaultHostname(): String {
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
        return if (host.isNotBlank()) "nuvio-$host" else "nuvio-desktop"
    }
}
