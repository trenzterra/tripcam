package com.trenzterra.tripcam

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper

/** Keeps a recent location while the camera is open, for geotagging photos and videos. */
class LocationTracker(private val ctx: Context) : LocationListener {
    private val lm = ctx.getSystemService(LocationManager::class.java)
    @Volatile var last: Location? = null; private set

    fun allowed() = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (!allowed()) return
        val providers = lm.getProviders(true)
        for (p in listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (p !in providers) continue
            runCatching { lm.getLastKnownLocation(p)?.let { onLocationChanged(it) } }
            runCatching { lm.requestLocationUpdates(p, 5_000L, 5f, this, Looper.getMainLooper()) }
        }
    }

    fun stop() { runCatching { lm.removeUpdates(this) } }

    /** null if we have nothing recent (older than 10 minutes isn't trusted). */
    fun fresh(): Location? = last?.takeIf { System.currentTimeMillis() - it.time < 10 * 60_000L }

    override fun onLocationChanged(l: Location) {
        val cur = last
        // prefer newer fixes, and more accurate ones when they're about as recent
        if (cur == null || l.time > cur.time + 10_000 || l.accuracy <= cur.accuracy) last = l
    }
}
