package com.nuvio.app.features.servers.tailscale

import android.content.Context
import android.os.Build
import android.system.Os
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
        get() {
            val ctx = appContext ?: return false
            if (AndroidTailscaleNativeBridge.isLoaded) return true
            if (AndroidTailscaleNativeBridge.loadError != null) return false
            return AndroidTailscaleNativeBridge.isBundled(ctx.applicationInfo?.nativeLibraryDir)
        }

    actual suspend fun ensureStarted(): TailscaleBridgeEndpoint = mutex.withLock {
        endpoint?.let { return@withLock it }
        withContext(Dispatchers.IO) {
            check(AndroidTailscaleNativeBridge.ensureLoaded()) {
                val detail = AndroidTailscaleNativeBridge.loadError?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    "Built-in Tailscale native library could not be loaded: $detail"
                } else {
                    "Built-in Tailscale native library is not bundled in this build."
                }
            }
            val ctx = checkNotNull(appContext) { "TailscalePlatformBridge not initialized." }
            val stateBase = File(ctx.filesDir, "tailscale").apply { mkdirs() }
            ensureAndroidTailscaleEnv(stateBase)
            val stateDir = stateBase.absolutePath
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
        if (AndroidTailscaleNativeBridge.isLoaded) {
            runCatching { AndroidTailscaleNativeBridge.nativeStop() }
        }
    }

    actual fun defaultHostname(): String {
        val model = Build.MODEL.orEmpty().ifBlank { "android" }
        return "nuvio-$model"
    }

    private fun ensureAndroidTailscaleEnv(baseDir: File) {
        val envDirs = mapOf(
            "TS_LOGS_DIR" to File(baseDir, "logs"),
            "HOME" to File(baseDir, "home"),
            "XDG_CACHE_HOME" to File(baseDir, "cache"),
            "XDG_CONFIG_HOME" to File(baseDir, "config"),
            "TMPDIR" to File(baseDir, "tmp"),
        )
        envDirs.forEach { (key, dir) ->
            runCatching {
                dir.mkdirs()
                Os.setenv(key, dir.absolutePath, true)
            }
        }
    }
}
