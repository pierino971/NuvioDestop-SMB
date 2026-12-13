package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.desktop.DesktopHostOs
import com.nuvio.app.features.settings.AppBrandingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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
        get() = DesktopTailscaleBinary.isAvailable()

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
            val started = try {
                ProcessBuilder(binary.absolutePath, "--state-dir", stateDir)
                    .start()
            } catch (err: IOException) {
                if (DesktopHostOs.current == DesktopHostOs.WINDOWS) {
                    throw IOException(
                        "Windows Defender or Firewall blocked ${AppBrandingRepository.effectiveAppName()}'s unsigned Tailscale helper (${binary.name}). " +
                            "Allow ${binary.absolutePath} in Windows Security / Firewall and try again.",
                        err,
                    )
                }
                throw err
            }
            val stderrLines = ArrayDeque<String>(32)
            val stderrReader = thread(name = "nuvio-tsbridge-stderr", isDaemon = true) {
                runCatching {
                    BufferedReader(InputStreamReader(started.errorStream, Charsets.UTF_8)).useLines { lines ->
                        lines.forEach { line ->
                            val trimmed = line.trim()
                            if (trimmed.isNotEmpty()) {
                                synchronized(stderrLines) {
                                    if (stderrLines.size >= 30) stderrLines.removeFirst()
                                    stderrLines.addLast(trimmed)
                                }
                            }
                        }
                    }
                }
            }
            val line = BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).readLine()
                ?: run {
                    runCatching { started.waitFor(500, TimeUnit.MILLISECONDS) }
                    runCatching { stderrReader.join(300) }
                    val recentStderr = synchronized(stderrLines) { stderrLines.joinToString(" | ") }
                    started.destroyForcibly()
                    if (DesktopHostOs.current == DesktopHostOs.WINDOWS) {
                        val suffix = if (recentStderr.isNotBlank()) " ($recentStderr)" else ""
                        error(
                            "Tailscale helper exited immediately. If Windows Defender or Firewall blocked " +
                                "${binary.name}, allow it in Windows Security and retry.$suffix",
                        )
                    }
                    val detail = if (recentStderr.isNotBlank()) ": $recentStderr" else ""
                    error("Tailscale bridge exited before advertising local loopback ports$detail")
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
            runCatching {
                if (!running.waitFor(2, TimeUnit.SECONDS)) {
                    running.destroyForcibly()
                }
            }
        }
    }

    actual fun defaultHostname(): String {
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
        return if (host.isNotBlank()) "nuvio-$host" else "nuvio-desktop"
    }
}
