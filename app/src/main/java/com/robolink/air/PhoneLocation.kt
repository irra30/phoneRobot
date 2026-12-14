package com.robolink.air

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/** The phone's own GNSS (Pixel 6: dual-frequency L1/L5). */
class PhoneLocation(ctx: Context) : LocationListener {
    private val lm = ctx.getSystemService(LocationManager::class.java)
    @Volatile var last: Location? = null; private set

    val hasFix: Boolean
        get() = last?.let { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 3_000_000_000L } ?: false

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this, Looper.getMainLooper())
        } catch (_: Exception) {}
    }

    fun stop() = lm.removeUpdates(this)

    override fun onLocationChanged(location: Location) { last = location }
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
}
