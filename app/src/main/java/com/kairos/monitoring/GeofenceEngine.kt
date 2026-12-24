package com.kairos.monitoring

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date

/**
 * Geofence engine: monitors device location against user-defined geofences
 * (circular zones). Emits enter/exit events to the dashboard via LocationService.
 *
 * Geofences are synced from the server via the /api/poll command channel:
 *   SET_GEOFENCES { geofences: [ { id, name, lat, lon, radius } ] }
 */
class GeofenceEngine(private val context: Context) {

    companion object {
        private const val TAG = "Geofence"
        private const val GEOFENCE_POLL_MS = 30_000L
    }

    private data class Geofence(
        val id: String,
        val name: String,
        val lat: Double,
        val lon: Double,
        val radius: Float
    )

    private val geofences = mutableListOf<Geofence>()
    private val insideIds = mutableSetOf<String>()
    private var locationManager: LocationManager? = null
    private var lastLocation: Location? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLocation = location
            evaluateGeofences(location)
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) return

        locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        try {
            locationManager?.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                GEOFENCE_POLL_MS,
                50f,
                locationListener
            )
            locationManager?.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER,
                GEOFENCE_POLL_MS,
                100f,
                locationListener
            )
        } catch (_: Exception) {}
    }

    fun stop() {
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {}
    }

    /** Replace the active geofence set (from server SET_GEOFENCES command). */
    fun setGeofences(json: JSONArray) {
        geofences.clear()
        insideIds.clear()
        for (i in 0 until json.length()) {
            try {
                val o = json.getJSONObject(i)
                geofences.add(
                    Geofence(
                        id = o.optString("id", "gf_$i"),
                        name = o.optString("name", "Geofence $i"),
                        lat = o.optDouble("lat", 0.0),
                        lon = o.optDouble("lon", 0.0),
                        radius = o.optDouble("radius", 500.0).toFloat()
                    )
                )
            } catch (_: Exception) {}
        }
        Log.i(TAG, "Geofences loaded: ${geofences.size}")
    }

    private fun evaluateGeofences(location: Location) {
        for (gf in geofences) {
            val results = FloatArray(1)
            android.location.Location.distanceBetween(
                location.latitude, location.longitude,
                gf.lat, gf.lon,
                results
            )
            val distance = results[0]
            val isInside = distance <= gf.radius
            val wasInside = insideIds.contains(gf.id)

            if (isInside && !wasInside) {
                insideIds.add(gf.id)
                emitGeofenceEvent("ENTER", gf, distance, location)
            } else if (!isInside && wasInside) {
                insideIds.remove(gf.id)
                emitGeofenceEvent("EXIT", gf, distance, location)
            }
        }
    }

    private fun emitGeofenceEvent(event: String, gf: Geofence, distance: Float, location: Location) {
        val payload = JSONObject().apply {
            put("type", "geofence_event")
            put("deviceId", android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID))
            put("event", event)
            put("geofenceId", gf.id)
            put("geofenceName", gf.name)
            put("lat", gf.lat)
            put("lon", gf.lon)
            put("radius", gf.radius)
            put("distance", distance)
            put("deviceLat", location.latitude)
            put("deviceLon", location.longitude)
            put("accuracy", location.accuracy)
            put("ts", System.currentTimeMillis())
        }
        // Deliver to LocationService for upload
        LocationService.dispatchGeofenceEvent(payload)
        Log.i(TAG, "Geofence $event: ${gf.name} (${distance.toInt()}m)")
    }

    fun getActiveGeofences(): JSONArray {
        val arr = JSONArray()
        for (gf in geofences) {
            arr.put(JSONObject().apply {
                put("id", gf.id)
                put("name", gf.name)
                put("lat", gf.lat)
                put("lon", gf.lon)
                put("radius", gf.radius)
                put("inside", insideIds.contains(gf.id))
            })
        }
        return arr
    }
}