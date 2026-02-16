package com.thiri.rescuecitizen

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.util.UUID

class CitizenMapActivity : ComponentActivity() {

    private lateinit var map: MapView
    private lateinit var tvStatus: TextView

    private lateinit var mqtt: MqttManager
    private lateinit var db: AppDatabase

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }

    // ---------- Region mapping (nearest center) ----------
    private data class RegionCenter(val id: String, val name: String, val lat: Double, val lng: Double)

    private val regions = listOf(
        RegionCenter("yangon_hlaing", "Yangon - Hlaing", 16.8412, 96.1303),
        RegionCenter("yangon_insein", "Yangon - Insein", 16.9025, 96.0996),
        RegionCenter("yangon_mayangone", "Yangon - Mayangone", 16.8645, 96.1326)
    )

    private fun pickNearestRegion(lat: Double, lng: Double): RegionCenter {
        fun dist2(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
            val dLat = aLat - bLat
            val dLng = aLng - bLng
            return dLat * dLat + dLng * dLng
        }
        return regions.minByOrNull { r -> dist2(lat, lng, r.lat, r.lng) } ?: regions.first()
    }

    // ---------- Markers ----------
    private var meMarker: Marker? = null
    private val affectedMarkers = mutableListOf<Marker>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // OSMDroid cache stored in app cache dir
        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(cacheDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(cacheDir, "osmdroid/tiles")

        setContentView(R.layout.activity_citizen_map)

        map = findViewById(R.id.map)
        tvStatus = findViewById(R.id.tvMapStatus)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)

        // Initial fallback center (Hlaing)
        map.controller.setZoom(13.0)
        map.controller.setCenter(GeoPoint(16.8412, 96.1303))

        db = AppDatabase.get(this)

        mqtt = MqttManager(this, "citizen-map-" + UUID.randomUUID())
        mqtt.connect(
            onConnected = { runOnUiThread { tvStatus.text = "✅ Connected. Getting location..." } },
            onError = { err -> runOnUiThread { tvStatus.text = "⚠ MQTT error: $err (cache still works)" } }
        )

        resolveUserRegionAndStart()
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        super.onPause()
        map.onPause()
    }

    private fun hasLocationPermission(): Boolean {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val coarseOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        return fineOk || coarseOk
    }

    @SuppressLint("MissingPermission")
    private fun resolveUserRegionAndStart() {
        if (!hasLocationPermission()) {
            val lat = 16.8412
            val lng = 96.1303
            startForRegion(pickNearestRegion(lat, lng), lat, lng, "No permission (fallback)")
            return
        }

        fused.lastLocation
            .addOnSuccessListener { loc ->
                val lat = loc?.latitude ?: 16.8412
                val lng = loc?.longitude ?: 96.1303
                startForRegion(pickNearestRegion(lat, lng), lat, lng, "Real location")
            }
            .addOnFailureListener {
                val lat = 16.8412
                val lng = 96.1303
                startForRegion(pickNearestRegion(lat, lng), lat, lng, "Location failed (fallback)")
            }
    }

    private fun startForRegion(region: RegionCenter, lat: Double, lng: Double, locationNote: String) {
        val userPoint = GeoPoint(lat, lng)
        map.controller.setZoom(14.0)
        map.controller.setCenter(userPoint)
        showMeMarker(userPoint)

        lifecycleScope.launch {
            val cutoff = (System.currentTimeMillis()-(24*60*60))

            db.affectedPlaceDao().observeByRegionLast24h(region.id, cutoff).collectLatest { list ->
                renderAffectedMarkers(list)
                runOnUiThread {
                    tvStatus.text = "📍 ${region.name} | Affected: ${list.size} | $locationNote"
                }
            }
        }

        subscribeAffectedPlaces(region.id)

        runOnUiThread {
            tvStatus.text = "📍 ${region.name} | Subscribing affected places... | $locationNote"
        }
    }

    private fun showMeMarker(p: GeoPoint) {
        val meIcon = ContextCompat.getDrawable(this, R.drawable.ic_me_pin) // ✅ no .xml

        if (meMarker == null) {
            meMarker = Marker(map).apply {
                title = "My location"
                position = p
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                if (meIcon != null) icon = meIcon
            }
            map.overlays.add(meMarker)
        } else {
            meMarker?.position = p
        }

        map.invalidate()
    }

    private fun subscribeAffectedPlaces(regionId: String) {
        val snapshotTopic = "tssh_rescue/affected_places_snapshot/$regionId"
        val streamTopic = "tssh_rescue/affected_places/$regionId"

        mqtt.subscribe(snapshotTopic, qos = 1, onMessage = { msg ->
            try {
                val arr = JSONArray(msg)
                val list = ArrayList<AffectedPlaceEntity>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(o.toAffectedEntity(regionId))
                }
                lifecycleScope.launch { db.affectedPlaceDao().upsertAll(list) }
            } catch (_: Exception) {}
        })

        mqtt.subscribe(streamTopic, qos = 1, onMessage = { msg ->
            try {
                val o = JSONObject(msg)
                val entity = o.toAffectedEntity(regionId)
                lifecycleScope.launch { db.affectedPlaceDao().upsert(entity) }
            } catch (_: Exception) {}
        })
    }

    private fun renderAffectedMarkers(list: List<AffectedPlaceEntity>) {
        affectedMarkers.forEach { map.overlays.remove(it) }
        affectedMarkers.clear()

        val show = list.take(120)

        for (p in show) {
            val m = Marker(map).apply {
                position = GeoPoint(p.lat, p.lng)
                val sevLabel = if (p.severity <= 0) "?" else p.severity.toString()
                title = "${p.type} • Sev $sevLabel"
                subDescription = "Title: ${p.title}\nStatus: ${p.status ?: "-"}"
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                icon = severityIcon(p.severity)
            }
            map.overlays.add(m)
            affectedMarkers.add(m)
        }

        map.invalidate()
    }

    // ✅ 1–2 Yellow, 3 Orange, 4–5 Red
    private fun severityIcon(sev: Int) =
        ContextCompat.getDrawable(
            this,
            when {
                sev >= 4 -> R.drawable.marker_red
                sev == 3 -> R.drawable.marker_orange
                sev == 1 || sev == 2 -> R.drawable.marker_yellow
                else -> R.drawable.marker_yellow // sev 0 unknown => show yellow
            }
        )
}

// ---- JSON -> Entity helper ----
private fun JSONObject.toAffectedEntity(defaultRegion: String): AffectedPlaceEntity {
    return AffectedPlaceEntity(
        id = optString("id", "p-" + System.currentTimeMillis()),
        region = optString("region", defaultRegion),
        caseId = optString("caseId", null),
        status = optString("status", null),
        note = optString("note", null),
        title = optString("title", "Affected place"),
        type = optString("type", "UNKNOWN"),
        severity = optInt("severity", 0),
        lat = getDouble("lat"),
        lng = getDouble("lng"),
        createdAt = optLong("createdAt", System.currentTimeMillis() / 1000)
    )
}
