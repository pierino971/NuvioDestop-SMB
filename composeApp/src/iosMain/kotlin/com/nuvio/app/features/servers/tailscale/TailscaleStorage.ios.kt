package com.nuvio.app.features.servers.tailscale

import platform.Foundation.NSUserDefaults

internal actual object TailscaleStorage {
    private const val KEY_AUTO_CONNECT = "nuvio.tailscale.auto_connect"

    actual fun readAutoConnect(): Boolean =
        NSUserDefaults.standardUserDefaults.boolForKey(KEY_AUTO_CONNECT)

    actual fun writeAutoConnect(enabled: Boolean) {
        NSUserDefaults.standardUserDefaults.setBool(enabled, forKey = KEY_AUTO_CONNECT)
    }
}
