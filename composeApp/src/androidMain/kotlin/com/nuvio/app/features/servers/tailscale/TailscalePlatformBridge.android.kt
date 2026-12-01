package com.nuvio.app.features.servers.tailscale

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.Volatile

internal actual object TailscalePlatformBridge {
    private val mutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var endpoint: TailscaleBridgeEndpoint? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    actual val isSupported: Boolean
        get() = AndroidTailscaleNativeBridge.isAvailable && appContext != null

    actual suspend fun ensureStarted(): TailscaleBridgeEndpoint = mutex.withLock {
        endpoint?.let { return@withLock it }
        withContext(Dispatchers.IO) {
            check(AndroidTailscaleNativeBridge.isAvailable) {
                val detail = AndroidTailscaleNativeBridge.loadError?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    "Built-in Tailscale native library could not be loaded: $detail"
                } else {
                    "Built-in Tailscale native library is not bundled in this build."
                }
            }
            val ctx = checkNotNull(appContext) { "TailscalePlatformBridge not initialized." }
            val stateDir = File(ctx.filesDir, "tailscale").apply { mkdirs() }.absolutePath
            val raw = AndroidTailscaleNativeBridge.nativeStart(stateDir)
            if (raw.startsWith("ERR|")) {
                error("Tailscale bridge start failed: ${raw.removePrefix("ERR|")}")
            }
            val parts = raw.split('|', limit = 3)
            check(parts.size == 3) { "Unexpected Tailscale bridge launch output: '$raw'" }
            val controlPort = parts[0].toInt()
            val socksPort = parts[1].toInt()
            val token = parts[2]
            TailscaleBridgeEndpoint(
                controlBaseUrl = "http://127.0.0.1:$controlPort",
                socksPort = socksPort,
                authToken = token,
                stateDir = stateDir,
            ).also { endpoint = it }
        }
    }

    actual fun shutdown() {
        endpoint = null
        if (AndroidTailscaleNativeBridge.isAvailable) {
            runCatching { AndroidTailscaleNativeBridge.nativeStop() }
        }
    }

    actual fun defaultHostname(): String {
        val model = Build.MODEL.orEmpty().ifBlank { "android" }
        return "nuvio-$model"
    }
}
