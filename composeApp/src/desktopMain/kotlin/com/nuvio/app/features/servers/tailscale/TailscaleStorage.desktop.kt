package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files

internal actual object TailscaleStorage {
    private val flagFile
        get() = DesktopStorage.rootDir.resolve("tailscale-auto-connect")

    actual fun readAutoConnect(): Boolean = runCatching {
        Files.isRegularFile(flagFile) && Files.readString(flagFile).trim() == "1"
    }.getOrDefault(false)

    actual fun writeAutoConnect(enabled: Boolean) {
        runCatching {
            if (enabled) {
                Files.createDirectories(flagFile.parent)
                Files.writeString(flagFile, "1")
            } else {
                Files.deleteIfExists(flagFile)
            }
        }
    }
}
