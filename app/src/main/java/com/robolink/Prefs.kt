package com.robolink

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface

class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("robolink", Context.MODE_PRIVATE)

    var groundHost: String
        get() = sp.getString("ground_host", "192.168.1.100")!!
        set(v) = sp.edit().putString("ground_host", v).apply()
    var port: Int
        get() = sp.getInt("port", 5600)
        set(v) = sp.edit().putInt("port", v).apply()
    var baud: Int
        get() = sp.getInt("baud", 115200)
        set(v) = sp.edit().putInt("baud", v).apply()
    var videoHeight: Int
        get() = sp.getInt("video_h", 720)
        set(v) = sp.edit().putInt("video_h", v).apply()
    var fps: Int
        get() = sp.getInt("fps", 30)
        set(v) = sp.edit().putInt("fps", v).apply()
    var bitrateKbps: Int
        get() = sp.getInt("bitrate", 2500)
        set(v) = sp.edit().putInt("bitrate", v).apply()
    var stabilization: Boolean
        get() = sp.getBoolean("stab", true)
        set(v) = sp.edit().putBoolean("stab", v).apply()
    var rotation: Int
        get() = sp.getInt("rotation", 0)
        set(v) = sp.edit().putInt("rotation", v).apply()
    var lastScreen: String
        get() = sp.getString("last_screen", "home")!!
        set(v) = sp.edit().putString("last_screen", v).apply()
}

/** This phone's IPv4 addresses, e.g. "wlan0: 192.168.1.5" (tun0 = Tailscale/VPN). */
fun localIps(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${nif.name}: ${it.hostAddress}" } }
} catch (_: Exception) { emptyList() }

/** e.g. "גרסה 1.23 · abc1234" */
fun appVersionLabel() = "גרסה ${BuildConfig.VERSION_NAME} · ${BuildConfig.GIT_SHA}"
