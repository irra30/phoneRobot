package com.robolink.air

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.robolink.BuildConfig
import com.robolink.MainActivity
import com.robolink.Prefs
import com.robolink.R
import com.robolink.link.LinkAuth
import com.robolink.link.PhoneStatus
import com.robolink.link.Pkt
import com.robolink.link.UdpLink
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class AirStatus(
    val running: Boolean = false,
    val ground: String = "",
    val groundOk: Boolean = false,
    val fcConnected: Boolean = false,
    val fcText: String = "",
    val fcRxBytes: Long = 0,
    val fcTxBytes: Long = 0,
    val videoOn: Boolean = false,
    val videoText: String = "",
    val gpsFix: Boolean = false,
    val aiText: String = "",
    val gpsText: String = "",
    val battery: Int = -1,
    val tempC: Float = 0f,
    val authOn: Boolean = false,
    val authRejected: Long = 0,
    val recText: String = "",
    val plandText: String = "",
    val plandOk: Boolean? = null,
    val error: String = "",
)

/**
 * Runs on the phone mounted on the vehicle: flight controller <-> UDP, camera -> UDP, phone GPS -> UDP.
 * Foreground service so it keeps running with the screen off.
 */
class AirService : Service() {
    companion object {
        val status = MutableStateFlow(AirStatus())
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, AirService::class.java))
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, AirService::class.java)) }
        private const val CHANNEL = "air"
    }

    private lateinit var prefs: Prefs
    private var link: UdpLink? = null
    private var fc: FcSerial? = null
    private var video: VideoStreamer? = null
    private var loc: PhoneLocation? = null
    private var detector: Detector? = null
    private var lander: MarkerLander? = null
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var resolving = false
    @Volatile private var error = ""
    @Volatile private var fcText = ""
    private val fcRx = AtomicLong()
    private val fcTx = AtomicLong()
    private val vidBytes = AtomicLong()
    private val vidFrames = AtomicInteger()
    private var lastVidBytes = 0L
    private var lastVidFrames = 0
    private var kbps = 0
    private var fps = 0f
    private var frameId = 0
    private var lastKeyReq = 0L
    private val recLock = Any()
    @Volatile private var recorder: Recorder? = null
    @Volatile private var restarting = false

    override fun onBind(intent: Intent?) = null

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        startInForeground()

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "robolink:air").apply { acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "robolink:air").apply { acquire() }

        val key = prefs.linkKey.trim()
        link = UdpLink(0, if (key.isNotEmpty()) LinkAuth(key) else null, ::onGroundPacket)
        resolveGround()

        fc = FcSerial(this, prefs.baud,
            onData = { d -> fcRx.addAndGet(d.size.toLong()); link?.send(Pkt.MAV, d) },
            onStatus = { _, text -> fcText = text },
        ).also { it.tryConnect() }

        detector = Detector(this,
            onResult = { r -> link?.send(Pkt.DETECTIONS, r.encode()) },
            onError = { error = it },
        )
        lander = MarkerLander(
            toFc = { d -> fc?.let { f -> if (f.connected) { f.write(d); fcTx.addAndGet(d.size.toLong()) } } },
            toGround = { b -> link?.send(Pkt.MARKER, b) },
            onError = { error = it },
        ).apply {
            enabled = prefs.plandOn; markerId = prefs.plandId; sizeMm = prefs.plandSizeMm
            rotation = prefs.plandRotation; mav.sysid = prefs.plandSysid
        }
        if (has(Manifest.permission.CAMERA)) startVideo() else error = "אין הרשאת מצלמה"
        if (has(Manifest.permission.ACCESS_FINE_LOCATION)) loc = PhoneLocation(this).also { it.start() }

        main.post(tick)
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "RoboLink", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("RoboLink – מצב רובוט")
            .setContentText("משדר וידאו, מיקום וטלמטריה")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        var types = 0
        if (Build.VERSION.SDK_INT >= 29) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (has(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (has(Manifest.permission.ACCESS_FINE_LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        ServiceCompat.startForeground(this, 1, n, types)
    }

    private fun startVideo(bitrateBps: Int = prefs.bitrateKbps * 1000, camera: String? = null) {
        val h = prefs.videoHeight
        val w = when (h) { 1080 -> 1920; 480 -> 640; else -> 1280 }
        video = VideoStreamer(this, w, h, prefs.fps, bitrateBps, prefs.stabilization, camera,
            onFrame = ::onVideoFrame,
            onError = { error = it },
        ).also {
            val d = detector
            val l = lander
            val vs = it
            it.analyzer = { img ->
                try { d?.process(img) } catch (_: Throwable) {}
                try { l?.process(img, vs.analysisIntrinsics) } catch (_: Throwable) {}
            }
            it.start()
        }
    }

    /** New resolution / frame rate: the encoder has to be rebuilt (the camera stays the same). */
    private fun restartVideo(height: Int, fps: Int) {
        if (restarting) return
        val old = video ?: return
        restarting = true
        prefs.videoHeight = height
        prefs.fps = fps
        stopRecording()
        val cam = old.cameraId
        val br = old.bitrate
        video = null
        old.stop()
        // give the old session time to release the camera
        main.postDelayed({ startVideo(br, cam); restarting = false }, 800)
    }

    private fun startRecording(rotation: Int) {
        val v = video ?: return
        val fmt = v.outputFormat ?: run { error = "הקלטה: המקודד עוד לא מוכן"; return }
        synchronized(recLock) {
            if (recorder != null) return
            recorder = try { Recorder(this, fmt, rotation) } catch (e: Exception) { error = "הקלטה נכשלה: ${e.message}"; null }
        }
        v.requestKeyframe()
    }

    private fun stopRecording() {
        synchronized(recLock) { recorder?.stop(); recorder = null }
    }

    private fun onVideoFrame(data: ByteArray, key: Boolean, ptsUs: Long) {
        synchronized(recLock) {
            try { recorder?.write(data, key, ptsUs) } catch (e: Exception) {
                error = "הקלטה נעצרה: ${e.message}"; recorder?.stop(); recorder = null
            }
        }
        sendVideo(data, key, ptsUs)
    }

    /** Split an H.264 access unit into UDP-sized chunks. */
    private fun sendVideo(data: ByteArray, key: Boolean, ptsUs: Long) {
        val l = link ?: return
        val id = frameId++
        val chunk = Pkt.VIDEO_CHUNK
        val count = (data.size + chunk - 1) / chunk
        // Network too slow: drop the whole frame now (a partial frame is useless). The ground sees the
        // gap, asks for a keyframe and lowers the bitrate.
        if (l.videoBacklog + count > UdpLink.VIDEO_QUEUE - 8) return
        if (video?.realtimeClock == true) {
            l.send(Pkt.FRAME_TS, ByteBuffer.allocate(12).putInt(id).putLong(ptsUs).array())
        }
        for (i in 0 until count) {
            val off = i * chunk
            val len = minOf(chunk, data.size - off)
            val b = ByteBuffer.allocate(2 + 9 + len)
            b.put(Pkt.MAGIC).put(Pkt.VIDEO.toByte())
            b.putInt(id).putShort(i.toShort()).putShort(count.toShort()).put((if (key) 1 else 0).toByte())
            b.put(data, off, len)
            l.sendVideo(b.array())
        }
        vidBytes.addAndGet(data.size.toLong())
        vidFrames.incrementAndGet()
    }

    private fun onGroundPacket(type: Int, b: ByteBuffer) {
        when (type) {
            Pkt.MAV -> {
                val d = ByteArray(b.remaining()); b.get(d)
                fc?.write(d)
                fcTx.addAndGet(d.size.toLong())
            }
            Pkt.PING -> link?.send(Pkt.PONG,
                ByteBuffer.allocate(16).putLong(b.long).putLong(SystemClock.elapsedRealtimeNanos() / 1000).array())
            Pkt.CAMERA_CMD -> {
                val v = video ?: return
                when (b.get().toInt()) {
                    1 -> { val n = b.get().toInt() and 0xff; val a = ByteArray(n); b.get(a); v.switchCamera(String(a)) }
                    2 -> v.setZoom(b.float)
                    3 -> v.setTorch(b.get().toInt() != 0)
                }
                main.postDelayed({ sendCameraInfo() }, 400)
            }
            Pkt.AI_CMD -> {
                detector?.enabled = b.get().toInt() != 0
                main.postDelayed({ sendCameraInfo() }, 200)
            }
            Pkt.PLAND_CMD -> {
                val l = lander ?: return
                val on = b.get().toInt() != 0
                val id = b.short.toInt().coerceIn(-1, 49)
                val size = (b.short.toInt() and 0xffff).coerceIn(20, 5000)
                val rot = (b.short.toInt() and 0xffff) % 360
                val sys = b.get().toInt() and 0xff
                l.markerId = id; l.sizeMm = size; l.rotation = rot
                if (sys in 1..254) l.mav.sysid = sys
                l.enabled = on
                prefs.plandOn = on; prefs.plandId = id; prefs.plandSizeMm = size
                prefs.plandRotation = rot; prefs.plandSysid = l.mav.sysid
            }
            Pkt.VIDEO_CMD -> {
                when (b.get().toInt()) {
                    1 -> video?.setBitrate(b.int.coerceIn(200, 12000) * 1000)
                    2 -> {
                        val h = b.short.toInt() and 0xffff
                        val f = b.get().toInt() and 0xff
                        if (h in listOf(480, 720, 1080) && f in listOf(30, 60)) main.post { restartVideo(h, f) }
                    }
                    3 -> {
                        val on = b.get().toInt() != 0
                        val rot = if (b.remaining() >= 2) b.short.toInt() else 0
                        main.post { if (on) startRecording(rot) else stopRecording() }
                    }
                }
                main.postDelayed({ sendCameraInfo() }, 400)
            }
            Pkt.KEYFRAME -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastKeyReq > 300) { lastKeyReq = now; video?.requestKeyframe() }
            }
        }
    }

    private fun ByteBuffer.putStr(s: String): ByteBuffer {
        val a = s.toByteArray().let { it.copyOf(minOf(it.size, 255)) }
        return put(a.size.toByte()).put(a)
    }

    private fun sendCameraInfo() {
        val v = video ?: return
        val b = ByteBuffer.allocate(1024)
        b.putStr(v.cameraId).putFloat(v.zoom).put((if (v.torch) 1 else 0).toByte())
        val cams = v.cameras.take(16)
        b.put(cams.size.toByte())
        for (c in cams) {
            b.putStr(c.id).put(c.facing.toByte()).putShort(c.orientation.toShort())
                .putFloat(c.zoomMin).putFloat(c.zoomMax).putFloat(c.focalMm)
                .put((if (c.hasFlash) 1 else 0).toByte())
        }
        val d = detector
        b.put((if (d?.enabled == true) 1 else 0).toByte()).put((d?.state ?: 2).toByte())
            .putShort((d?.lastMs ?: 0).coerceAtMost(65535).toShort())
        val rec = recorder
        b.putInt(v.bitrate / 1000).putShort(v.height.toShort()).put(v.fps.toByte())
            .put((if (rec != null) 1 else 0).toByte())
            .putInt(rec?.let { ((System.currentTimeMillis() - it.startedAtMs) / 1000).toInt() } ?: 0)
        link?.send(Pkt.CAMERA_INFO, b.array().copyOf(b.position()))
    }

    private fun resolveGround() {
        if (resolving) return
        resolving = true
        val host = prefs.groundHost.trim()
        val port = prefs.port
        thread(name = "resolve") {
            try {
                link?.remote = InetSocketAddress(InetAddress.getByName(host), port)
                if (error.startsWith("כתובת")) error = ""
            } catch (e: Exception) {
                error = "כתובת תחנת קרקע לא תקינה: $host"
            } finally {
                resolving = false
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val l = link
            if (l?.remote == null) resolveGround()
            val f = fc
            if (f != null && !f.connected) f.tryConnect()

            val vb = vidBytes.get(); val vf = vidFrames.get()
            kbps = ((vb - lastVidBytes) * 8 / 1000).toInt()
            fps = (vf - lastVidFrames).toFloat()
            lastVidBytes = vb; lastVidFrames = vf

            val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempC = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
            val level = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val thermal = if (Build.VERSION.SDK_INT >= 29) getSystemService(PowerManager::class.java).currentThermalStatus else 0

            val p = loc?.last
            val v = video
            val st = PhoneStatus(
                lat = p?.latitude ?: 0.0, lon = p?.longitude ?: 0.0, alt = p?.altitude?.toFloat() ?: 0f,
                speed = p?.speed ?: 0f, bearing = p?.bearing ?: 0f, accuracy = p?.accuracy ?: 0f,
                hasFix = loc?.hasFix == true, battery = level, tempC = tempC, thermal = thermal,
                fcConnected = f?.connected == true, videoOn = v?.running == true,
                videoW = v?.width ?: 0, videoH = v?.height ?: 0, fps = fps, kbps = kbps, fcRxBytes = fcRx.get(),
                appVersion = BuildConfig.VERSION_CODE,
            )
            l?.send(Pkt.STATUS, st.encode())
            sendCameraInfo()
            lander?.reportIfIdle()

            val groundOk = l != null && SystemClock.elapsedRealtime() - l.lastRxMs < 3000
            status.value = AirStatus(
                running = true,
                ground = l?.remote?.let { "${it.address.hostAddress}:${it.port}" } ?: prefs.groundHost,
                groundOk = groundOk,
                fcConnected = f?.connected == true,
                fcText = fcText,
                fcRxBytes = fcRx.get(), fcTxBytes = fcTx.get(),
                videoOn = v?.running == true,
                videoText = if (v != null) "${v.width}x${v.height} · ${fps.toInt()} fps · $kbps kbps" else "כבוי",
                gpsFix = st.hasFix,
                aiText = detector?.let { d -> if (!d.enabled) "כבוי" else when (d.state) {
                    0 -> "טוען מודל…"; 1 -> "פעיל · ${d.lastMs}ms לפריים (CPU)"; 3 -> "פעיל · ${d.lastMs}ms לפריים (GPU)"; else -> "נכשל" } } ?: "",
                gpsText = if (p != null) "%.6f, %.6f ±%.0fm".format(p.latitude, p.longitude, p.accuracy) else "מחפש לוויינים…",
                battery = level, tempC = tempC,
                authOn = prefs.linkKey.isNotBlank(),
                authRejected = l?.rejected?.get() ?: 0,
                plandText = lander?.let { m -> if (!m.enabled) "כבוי" else when (m.state) {
                    0 -> "טוען…"; 2 -> "נכשל"
                    else -> if (SystemClock.elapsedRealtime() - m.lastFoundMs < 1000) {
                        val t = m.lastTarget
                        "סמן נמצא" + (t?.let { " · %.1f מ׳".format(it.distance) } ?: "") + " · נשלחו ${m.sent}"
                    } else "מחפש סמן · נשלחו ${m.sent}" } } ?: "",
                plandOk = lander?.let { m -> if (!m.enabled) null else m.state == 1 && SystemClock.elapsedRealtime() - m.lastFoundMs < 1000 },
                recText = recorder?.let { r -> val sec = (System.currentTimeMillis() - r.startedAtMs) / 1000
                    "מקליט %d:%02d".format(sec / 60, sec % 60) } ?: "",
                error = error,
            )
            main.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        stopRecording()
        video?.stop()
        detector?.close()
        lander?.close()
        fc?.release()
        loc?.stop()
        link?.close()
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        status.value = AirStatus(running = false)
        super.onDestroy()
    }
}
