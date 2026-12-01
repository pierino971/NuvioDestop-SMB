@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.features.servers.tailscale.native.nuvio_tsbridge_free_string
import com.nuvio.app.features.servers.tailscale.native.nuvio_tsbridge_start
import com.nuvio.app.features.servers.tailscale.native.nuvio_tsbridge_stop
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIDevice
import kotlin.concurrent.Volatile

internal actual object TailscalePlatformBridge {
    private val mutex = Mutex()

    @Volatile
    private var endpoint: TailscaleBridgeEndpoint? = null

    actual val isSupported: Boolean = true

    actual suspend fun ensureStarted(): TailscaleBridgeEndpoint = mutex.withLock {
        endpoint?.let { return@withLock it }
        withContext(Dispatchers.Default) {
            val appSupport = (
                NSSearchPathForDirectoriesInDomains(
                    NSApplicationSupportDirectory,
                    NSUserDomainMask,
                    true,
                ).firstOrNull() as? String
                ) ?: "${NSHomeDirectory()}/Library/Application Support"
            val stateDir = "$appSupport/tailscale"
            NSFileManager.defaultManager.createDirectoryAtPath(
                stateDir,
                true,
                null,
                null,
            )
            val ptr = nuvio_tsbridge_start(stateDir)
                ?: error("Failed to start embedded Tailscale bridge.")
            val raw = try {
                ptr.toKString()
            } finally {
                nuvio_tsbridge_free_string(ptr)
            }
            if (raw.startsWith("ERR|")) {
                error("Tailscale bridge start failed: ${raw.removePrefix("ERR|")}")
            }
            val parts = raw.split('|', limit = 3)
            check(parts.size == 3) { "Unexpected Tailscale bridge launch output: '$raw'" }
            TailscaleBridgeEndpoint(
                controlBaseUrl = "http://127.0.0.1:${parts[0].toInt()}",
                socksPort = parts[1].toInt(),
                authToken = parts[2],
                stateDir = stateDir,
            ).also { endpoint = it }
        }
    }

    actual fun shutdown() {
        endpoint = null
        nuvio_tsbridge_stop()
    }

    actual fun defaultHostname(): String {
        val name = UIDevice.currentDevice.name.trim()
        return if (name.isNotEmpty()) "nuvio-$name" else "nuvio-ios"
    }
}
