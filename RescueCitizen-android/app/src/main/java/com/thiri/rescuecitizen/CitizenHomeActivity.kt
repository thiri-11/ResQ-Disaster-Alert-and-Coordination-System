package com.thiri.rescuecitizen

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import org.osmdroid.views.overlay.Overlay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.round
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

class CitizenHomeActivity : AppCompatActivity() {

    private val regionId = "yangon_hlaing"

    private fun sosTopic() = "tssh_rescue/sos/$regionId"
    private fun alertTopic() = "tssh_rescue/alerts/$regionId"
    private fun caseStatusBroadcastTopic() = "tssh_rescue/case_status_broadcast/$regionId"
    private fun affectedSnapshotTopic() = "tssh_rescue/affected_places_snapshot/$regionId"
    private fun affectedStreamTopic() = "tssh_rescue/affected_places/$regionId"

    private lateinit var mqtt: MqttManager
    private lateinit var db: AppDatabase
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }

    private lateinit var homeMap: MapView
    private lateinit var tvOverlay: TextView
    private lateinit var tvAlert: TextView
    private lateinit var rvRecent: RecyclerView
    private lateinit var btnSend: Button
    private lateinit var btnHistory: Button

    private lateinit var spType: Spinner
    private val sosTypes = listOf("FIRE", "FLOOD", "EARTHQUAKE")

    private var meMarker: Marker? = null
    private val affectedMarkers = mutableListOf<Marker>()
    private lateinit var affectedAdapter: AffectedAdapter

    private lateinit var myCaseId: String

    // Red panel ONLY shows Alert
    private var lastAlertText: String = "No alerts yet."
    private fun renderAlertBox() {
        tvAlert.text = "🚨 Alert:\n$lastAlertText"
    }

    // Small status line in overlay (e.g., "✅ SOS sent...")
    private var bannerLine: String = ""
    private fun renderOverlayText(base: String) {
        val extra = if (bannerLine.isNotBlank()) "\n$bannerLine" else ""
        tvOverlay.text = base + extra
    }

    private var subscribedOnce = false

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            resolveLocationAndUpdateMap()
        }

    // ---------- Blue Animated Ring ----------
    private var ringOverlay: PulsingRingOverlay? = null
    private val ringHandler = Handler(Looper.getMainLooper())
    private var ringTicking = false

    private val ringRunnable = object : Runnable {
        override fun run() {
            if (!ringTicking) return
            homeMap.invalidate()
            ringHandler.postDelayed(this, 33)
        }
    }

    private fun startBlueRing(center: GeoPoint) {
        runOnUiThread {
            ringOverlay?.let { homeMap.overlays.remove(it) }
            ringOverlay = PulsingRingOverlay(center).also { homeMap.overlays.add(it) }

            if (!ringTicking) {
                ringTicking = true
                ringHandler.post(ringRunnable)
            }
            homeMap.invalidate()
        }
    }

    private fun stopBlueRing() {
        runOnUiThread {
            ringOverlay?.let { homeMap.overlays.remove(it) }
            ringOverlay = null
            homeMap.invalidate()

            ringTicking = false
            ringHandler.removeCallbacks(ringRunnable)
        }
    }

    private val NOTIF_CHANNEL_ID = "rc_incident_channel_v1000"

    // avoid repeated notification for retained IN_PROGRESS message
    private var lastNotifiedKey: String? = null

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op */ }

    private fun ensureNotificationsReady() {
        android.util.Log.d("CITIZEN", "ensureNotificationsReady() called")
        createNotificationChannel()
        logChannelState()

        // Android 13+ permission only (you are Android 12, so this won't run)
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // If notifications are disabled at system/app level, nothing will ring.
        val enabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        android.util.Log.d("CITIZEN", "areNotificationsEnabled=$enabled")
        if (!enabled) {
            bannerLine = "⚠ Notifications disabled. Enable in Settings."
            renderOverlayText("Region: $regionId\nmyCaseId: $myCaseId")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) != null) return

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val ch = NotificationChannel(
            NOTIF_CHANNEL_ID,
            "Incident Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts when admin marks incident IN_PROGRESS"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 250, 150, 250, 150, 400)
            setSound(soundUri, attrs)
        }

        nm.createNotificationChannel(ch)
    }

    private fun logChannelState() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = nm.getNotificationChannel(NOTIF_CHANNEL_ID)
        if (ch == null) {
            android.util.Log.d("CITIZEN", "Channel NOT FOUND: $NOTIF_CHANNEL_ID")
            return
        }

        android.util.Log.d(
            "CITIZEN",
            "Channel state: importance=${ch.importance} " +
                    "vibration=${ch.shouldVibrate()} " +
                    "sound=${ch.sound} attrs=${ch.audioAttributes}"
        )
    }

    // Fallback vibration (works even if notification sound is blocked, unless device blocks vibration)
    private fun vibrateNow() {
        val pattern = longArrayOf(0, 200, 120, 200, 120, 400)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}
    }

    // Fallback sound (some phones block this in silent/DND)
    private fun playAlertSound() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            RingtoneManager.getRingtone(applicationContext, uri)?.play()
        } catch (_: Exception) {}
    }

    private fun showInProgressNotification(caseId: String, type: String) {
        android.util.Log.d("CITIZEN", "notify() executing now")

        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            // Help user find the problem quickly
            bannerLine = "⚠ Notifications OFF. Open Settings and enable."
            renderOverlayText("Region: $regionId\nmyCaseId: $myCaseId")
            openAppNotificationSettings()
            return
        }

        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val openIntent = Intent(this, CitizenHomeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val text = "Stay Alert: $type is happening now in $regionId"

        val notif = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            // keep your launcher icon to avoid resource errors
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Disaster In Progress")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val uniqueId = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        nm.notify(uniqueId, notif)
    }

    private fun openAppNotificationSettings() {
        try {
            val intent = Intent().apply {
                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }
    // ===================== END NOTIFICATION =====================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(cacheDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(cacheDir, "osmdroid/tiles")

        setContentView(R.layout.activity_citizen_home)

        homeMap = findViewById(R.id.homeMap)
        tvOverlay = findViewById(R.id.tvMapOverlay)
        tvAlert = findViewById(R.id.tvAlertBox)
        rvRecent = findViewById(R.id.rvRecentAffected)

        btnSend = findViewById(R.id.btnSendSos)
        btnHistory = findViewById(R.id.btnMySentHistory)

        spType = findViewById(R.id.spType)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sosTypes)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spType.adapter = adapter
        spType.setSelection(0)

        db = AppDatabase.get(this)
        myCaseId = SosPrefs.getOrCreateCaseId(this)

        homeMap.setTileSource(TileSourceFactory.MAPNIK)
        homeMap.setMultiTouchControls(true)
        homeMap.setUseDataConnection(true)

        val fallback = GeoPoint(16.8412, 96.1303)
        homeMap.controller.setZoom(13.0)
        homeMap.controller.setCenter(fallback)

        renderOverlayText("Getting location…\nRegion: $regionId\nmyCaseId: $myCaseId")
        renderAlertBox()

        affectedAdapter = AffectedAdapter { item ->
            val p = GeoPoint(item.lat, item.lng)
            homeMap.controller.setZoom(16.0)
            homeMap.controller.setCenter(p)
        }
        rvRecent.layoutManager = LinearLayoutManager(this)
        rvRecent.adapter = affectedAdapter

        lifecycleScope.launch {
            val cutoff = (System.currentTimeMillis()-(24*60*60))

            db.affectedPlaceDao().observeByRegionLast24h(regionId, cutoff).collectLatest { list ->
                affectedAdapter.submit(list.take(50))
                renderAffectedMarkersLatestOnly(list)
            }
        }

        ensureNotificationsReady()


        mqtt = MqttManager(this, "citizen-$myCaseId")
        mqtt.connect(
            onConnected = {
                android.util.Log.d("CITIZEN", "MQTT CONNECTED -> subscribing topics now")

                runOnUiThread {
                    renderOverlayText("✅ Connected.\nRegion: $regionId\nmyCaseId: $myCaseId")
                }
                if (!subscribedOnce) {
                    subscribedOnce = true
                    subscribeAllTopics()
                }
            },
            onError = { err ->
                runOnUiThread {
                    renderOverlayText("⚠ MQTT error: $err\nRegion: $regionId\nmyCaseId: $myCaseId")
                }
            }
        )

        ensureLocationPermission()
        resolveLocationAndUpdateMap()

        btnSend.setOnClickListener {
            if (!mqtt.isConnected()) {
                bannerLine = "⚠ Not connected yet. Please wait…"
                renderOverlayText("Region: $regionId\nmyCaseId: $myCaseId")
                return@setOnClickListener
            }
            val selected = spType.selectedItem?.toString() ?: "FIRE"
            sendSosWithLocation(selected)
        }

        btnHistory.setOnClickListener {
            startActivity(Intent(this, SentHistoryActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        homeMap.onResume()
    }

    override fun onPause() {
        super.onPause()
        homeMap.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBlueRing()
        try { mqtt.disconnect() } catch (_: Exception) {}
    }

    private fun subscribeAllTopics() {

        // (1) Alert broadcast (retained)
        mqtt.subscribe(
            topic = alertTopic(),
            qos = 1,
            onMessage = { msg ->
                lastAlertText = if (msg.trim().isEmpty()) "No alerts yet." else prettyAlert(msg)
                runOnUiThread { renderAlertBox() }
            }
        )

        // (2) Case status broadcast (retained latest; cleared on RESOLVED)
        mqtt.subscribe(
            topic = caseStatusBroadcastTopic(),
            qos = 1,
            onMessage = { msg ->
                android.util.Log.d("CITIZEN", "BCAST RAW = $msg")
                if (msg.trim().isEmpty()) {
                    stopBlueRing()
                    lastNotifiedKey = null
                    return@subscribe
                }

                try {
                    val o = JSONObject(msg)
                    val st = o.optString("status", "")
                    val caseId = o.optString("caseId", "")
                    val type = o.optString("type", "INCIDENT")
                    val lat = o.optDouble("lat", Double.NaN)
                    val lng = o.optDouble("lng", Double.NaN)

                    if (st == "RESOLVED") {
                        stopBlueRing()
                        lastNotifiedKey = null
                        if (caseId == myCaseId) {
                            bannerLine = ""
                            runOnUiThread {
                                renderOverlayText("✅ Connected.\nRegion: $regionId\nmyCaseId: $myCaseId")
                            }
                        }
                        return@subscribe
                    }

                    if (st == "IN_PROGRESS") {
                        android.util.Log.d("CITIZEN", "IN_PROGRESS received -> will notify. caseId=$caseId type=$type")
                        runOnUiThread {
                            //bannerLine = "🔔 IN_PROGRESS received for case=$caseId"
                            renderOverlayText("✅ Connected.\nRegion: $regionId\nmyCaseId: $myCaseId")
                        }

                        val p =
                            if (!lat.isNaN() && !lng.isNaN()) GeoPoint(lat, lng)
                            else (homeMap.mapCenter as? GeoPoint) ?: GeoPoint(16.8412, 96.1303)

                        startBlueRing(p)

                        // ✅ dedup retained same message
                        val key = o.optString("id", "")
                        if (lastNotifiedKey != key) {
                            lastNotifiedKey = key
                            vibrateNow()
                            playAlertSound()
                            showInProgressNotification(caseId = caseId, type = type)


                        }
                    } else {
                        stopBlueRing()
                    }
                } catch (_: Exception) {}
            }
        )

        // (3) affected snapshot (retained array)
        mqtt.subscribe(
            topic = affectedSnapshotTopic(),
            qos = 1,
            onMessage = { msg ->
                try {
                    val arr = JSONArray(msg)
                    val list = ArrayList<AffectedPlaceEntity>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        list.add(o.toAffectedEntity(defaultRegion = regionId))
                    }
                    lifecycleScope.launch { db.affectedPlaceDao().upsertAll(list) }
                } catch (_: Exception) {}
            }
        )

        // (4) affected stream events
        mqtt.subscribe(
            topic = affectedStreamTopic(),
            qos = 1,
            onMessage = { msg ->
                try {
                    val o = JSONObject(msg)
                    val entity = o.toAffectedEntity(defaultRegion = regionId)
                    lifecycleScope.launch { db.affectedPlaceDao().upsert(entity) }
                } catch (_: Exception) {}
            }
        )
    }

    private fun prettyAlert(raw: String): String {
        return try {
            val o = JSONObject(raw)
            val message = o.optString("message", raw)
            val region = o.optString("regionName", o.optString("region", regionId))
            val createdAt = o.optLong("createdAt", 0L)
            val timeStr = if (createdAt > 0) formatEpochSec(createdAt) else "-"
            "Region: $region\nTime: $timeStr\nMessage: $message"
        } catch (_: Exception) {
            raw
        }
    }

    private fun formatEpochSec(sec: Long): String {
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(sec * 1000))
        } catch (_: Exception) {
            sec.toString()
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val coarseOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        return fineOk || coarseOk
    }

    private fun ensureLocationPermission() {
        if (!hasLocationPermission()) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveLocationAndUpdateMap() {
        if (!hasLocationPermission()) {
            showMeMarker(GeoPoint(16.8412, 96.1303), "No permission (fallback)")
            return
        }

        fused.lastLocation
            .addOnSuccessListener { loc ->
                val lat = loc?.latitude ?: 16.8412
                val lng = loc?.longitude ?: 96.1303
                showMeMarker(GeoPoint(lat, lng), "My location")
            }
            .addOnFailureListener {
                showMeMarker(GeoPoint(16.8412, 96.1303), "Location failed (fallback)")
            }
    }

    private fun showMeMarker(p: GeoPoint, label: String) {
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_me_pin)

        if (meMarker == null) {
            meMarker = Marker(homeMap).apply {
                title = label
                position = p
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                if (icon != null) this.icon = icon
            }
            homeMap.overlays.add(meMarker)
        } else {
            meMarker?.position = p
            meMarker?.title = label
        }

        homeMap.controller.setCenter(p)
        homeMap.invalidate()

        renderOverlayText("📍 $label: ${p.latitude}, ${p.longitude}\nRegion: $regionId\nmyCaseId: $myCaseId")
    }

    private fun renderAffectedMarkersLatestOnly(all: List<AffectedPlaceEntity>) {
        affectedMarkers.forEach { homeMap.overlays.remove(it) }
        affectedMarkers.clear()

        fun keyFor(p: AffectedPlaceEntity): String {
            fun r4(x: Double) = round(x * 10_000.0) / 10_000.0
            return "${r4(p.lat)}:${r4(p.lng)}"
        }

        fun idMs(id: String?): Long {
            if (id == null) return 0L
            val parts = id.split("-")
            return parts.lastOrNull()?.toLongOrNull() ?: 0L
        }

        val latestPerPlace = all
            .groupBy { keyFor(it) }
            .mapNotNull { (_, list) ->
                list.maxWithOrNull(
                    compareBy<AffectedPlaceEntity> { it.createdAt }
                        .thenBy { idMs(it.id) }
                )
            }
            .sortedWith(
                compareByDescending<AffectedPlaceEntity> { it.createdAt }
                    .thenByDescending { idMs(it.id) }
            )
            .take(150)

        var ringCenter: GeoPoint? = null
        var shouldRing = false

        for (p in latestPerPlace) {
            val m = Marker(homeMap).apply {
                position = GeoPoint(p.lat, p.lng)
                val sevLabel = if (p.severity <= 0) "?" else p.severity.toString()
                title = "${p.type} • Sev $sevLabel"

                val timeStr = try { formatEpochSec(p.createdAt) } catch (_: Exception) { p.createdAt.toString() }
                subDescription =
                            "Status: ${p.status ?: "-"}\n" +"\n" +
                            "Time: $timeStr\n" +
                            (p.note?.let { "Note: $it" } ?: "")

                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                icon = severityIcon(p.severity)
            }
            homeMap.overlays.add(m)
            affectedMarkers.add(m)

            if (!shouldRing) {
                val st = p.status ?: ""
                if (st == "IN_PROGRESS" || (p.severity == 0 && st != "RESOLVED")) {
                    shouldRing = true
                    ringCenter = GeoPoint(p.lat, p.lng)
                }
            }
        }

        if (shouldRing && ringCenter != null) startBlueRing(ringCenter!!)
        else stopBlueRing()

        homeMap.invalidate()
    }

    private fun severityIcon(sev: Int) =
        ContextCompat.getDrawable(
            this,
            when {
                sev >= 4 -> R.drawable.marker_red
                sev == 3 -> R.drawable.marker_orange
                else -> R.drawable.marker_yellow
            }
        )

    @SuppressLint("MissingPermission")
    private fun sendSosWithLocation(type: String) {
        val nowSec = System.currentTimeMillis() / 1000
        val sosId = "s-" + System.currentTimeMillis()

        fun publish(lat: Double, lng: Double, note: String) {
            val obj = JSONObject().apply {
                put("caseId", myCaseId)
                put("region", regionId)
                put("createdAt", nowSec)
                put("lat", lat)
                put("lng", lng)
                put("type", type)
                put("note", note)
            }

            mqtt.publish(
                topic = sosTopic(),
                payload = obj.toString(),
                qos = 1,
                retained = false,
                onSuccess = {
                    lifecycleScope.launch {
                        try {
                            db.sosSentDao().upsert(
                                SosSentEntity(
                                    id = sosId,
                                    region = regionId,
                                    caseId = myCaseId,
                                    type = type,
                                    note = note,
                                    lat = lat,
                                    lng = lng,
                                    createdAt = nowSec
                                )
                            )
                        } catch (_: Exception) {}
                    }

                    runOnUiThread {
                        bannerLine = "Alert sent for ($type)"
                        renderOverlayText("✅ Connected.\nRegion: $regionId\nmyCaseId: $myCaseId")
                    }
                },
                onError = { err ->
                    runOnUiThread {
                        bannerLine = "❌ SOS failed: $err"
                        renderOverlayText("✅ Connected.\nRegion: $regionId\nmyCaseId: $myCaseId")
                    }
                }
            )
        }

        if (!hasLocationPermission()) {
            publish(16.8412, 96.1303, "Need help (fallback)")
            return
        }

        fused.lastLocation
            .addOnSuccessListener { loc ->
                val lat = loc?.latitude ?: 16.8412
                val lng = loc?.longitude ?: 96.1303
                publish(lat, lng, "Need help")
            }
            .addOnFailureListener {
                publish(16.8412, 96.1303, "Need help (fallback)")
            }
    }
}

private class AffectedAdapter(
    private val onClick: (AffectedPlaceEntity) -> Unit
) : RecyclerView.Adapter<AffectedAdapter.VH>() {

    private val items = mutableListOf<AffectedPlaceEntity>()
    private val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    fun submit(list: List<AffectedPlaceEntity>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tv1: TextView = v.findViewById(android.R.id.text1)
        val tv2: TextView = v.findViewById(android.R.id.text2)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(android.R.layout.simple_list_item_2, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val a = items[position]
        val sevLabel = if (a.severity <= 0) "?" else a.severity.toString()
        holder.tv1.text = "${a.type} • Sev $sevLabel • ${a.status ?: "HISTORY"}"
        holder.tv2.text = "${a.title} • ${sdf.format(Date(a.createdAt * 1000))}\n(${a.lat}, ${a.lng})"
        holder.itemView.setOnClickListener { onClick(a) }
    }

    override fun getItemCount() = items.size
}

private fun JSONObject.toAffectedEntity(defaultRegion: String): AffectedPlaceEntity {
    return AffectedPlaceEntity(
        id = optString("id", "p-" + System.currentTimeMillis()),
        region = optString("region", defaultRegion),
        caseId = optString("caseId", null),
        status = optString("status", null),
        type = optString("type", "UNKNOWN"),
        severity = optInt("severity", 0),
        title = optString("title", "Affected place"),
        note = optString("note", null),
        lat = getDouble("lat"),
        lng = getDouble("lng"),
        createdAt = optLong("createdAt", System.currentTimeMillis() / 1000)
    )
}

private class PulsingRingOverlay(
    var center: GeoPoint
) : Overlay() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        setARGB(220, 0, 122, 255) // blue
    }

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val proj = mapView.projection ?: return

        val p = Point()
        proj.toPixels(center, p)

        val t = (SystemClock.uptimeMillis() % 1200L) / 1200f
        val radius = 40f + (t * 140f)
        val alpha = (220 * (1f - t)).toInt().coerceIn(0, 220)

        paint.alpha = alpha
        c.drawCircle(p.x.toFloat(), p.y.toFloat(), radius, paint)
    }
}

