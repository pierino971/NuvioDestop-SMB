package com.nuvio.app.features.servers.tailscale

import com.nuvio.app.core.storage.DesktopCache
import com.nuvio.app.features.player.desktop.DesktopHostOs
import java.io.File
import java.util.Locale

internal object DesktopTailscaleBinary {
    private val availabilityLazy = lazy {
        val platform = DesktopHostOs.current
        if (!isSupportedArch(platform)) return@lazy false
        val directory = directoryName(platform)
        val name = binaryName(platform)
        if (directory.isEmpty() || name.isEmpty()) return@lazy false
        packagedBinary(directory, name) != null ||
            sourceBinary(directory, name) != null ||
            DesktopTailscaleBinary::class.java.getResource("/native/$directory/$name") != null
    }

    @Volatile
    private var cachedResolved: File? = null

    /** Cheap, non-extracting check safe to call on the UI thread. */
    fun isAvailable(): Boolean = availabilityLazy.value

    fun resolveOrNull(): File? {
        cachedResolved?.takeIf(File::isFile)?.let { return it }
        val platform = DesktopHostOs.current
        if (!isSupportedArch(platform)) return null
        val directory = directoryName(platform)
        val name = binaryName(platform)
        val resolved = packagedBinary(directory, name)
            ?: sourceBinary(directory, name)
            ?: extractedBinary(directory, name)
        cachedResolved = resolved
        return resolved
    }

    private fun binaryName(platform: DesktopHostOs): String = when (platform) {
        DesktopHostOs.WINDOWS -> "nuvio-tsbridge.exe"
        DesktopHostOs.MACOS, DesktopHostOs.LINUX -> "nuvio-tsbridge"
        DesktopHostOs.UNKNOWN -> ""
    }

    private fun directoryName(platform: DesktopHostOs): String = when (platform) {
        DesktopHostOs.MACOS -> "macos"
        DesktopHostOs.WINDOWS -> "windows"
        DesktopHostOs.LINUX -> "linux"
        DesktopHostOs.UNKNOWN -> ""
    }

    private fun isSupportedArch(platform: DesktopHostOs): Boolean {
        if (platform == DesktopHostOs.UNKNOWN) return false
        if (platform == DesktopHostOs.MACOS) return true
        val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        return arch in setOf("amd64", "x86_64", "x64", "aarch64", "arm64")
    }

    private fun packagedBinary(directory: String, name: String): File? {
        if (directory.isEmpty() || name.isEmpty()) return null
        return System.getProperty("compose.application.resources.dir")
            ?.takeIf(String::isNotBlank)
            ?.let { File(it, "native/$directory/$name") }
            ?.takeIf(File::isFile)
            ?.also { it.setExecutable(true) }
    }

    private fun sourceBinary(directory: String, name: String): File? {
        if (directory.isEmpty() || name.isEmpty()) return null
        return listOf(
            File("src/desktopMain/native/$directory/tailscale/$name"),
            File("composeApp/src/desktopMain/native/$directory/tailscale/$name"),
        ).firstOrNull(File::isFile)?.also { it.setExecutable(true) }
    }

    private fun extractedBinary(directory: String, name: String): File? {
        if (directory.isEmpty() || name.isEmpty()) return null
        val resource = DesktopTailscaleBinary::class.java
            .getResource("/native/$directory/$name")
            ?: return null
        val installed = DesktopCache.installVersionedResources("nuvio-tailscale/$directory", mapOf(name to resource))
            .resolve(name)
            .toFile()
        installed.setExecutable(true)
        return installed
    }
}
