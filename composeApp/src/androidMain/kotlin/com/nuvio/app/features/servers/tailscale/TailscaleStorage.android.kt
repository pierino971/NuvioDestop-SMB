package com.nuvio.app.features.servers.tailscale

import android.content.Context
import android.content.SharedPreferences

internal actual object TailscaleStorage {
    private const val KEY_AUTO_CONNECT = "auto_connect"
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("nuvio_tailscale", Context.MODE_PRIVATE)
    }

    actual fun readAutoConnect(): Boolean = prefs?.getBoolean(KEY_AUTO_CONNECT, false) ?: false

    actual fun writeAutoConnect(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_AUTO_CONNECT, enabled)?.apply()
    }
}
