package com.robolink.ground

import android.app.Application
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robolink.Prefs
import com.robolink.link.PhoneStatus
import com.robolink.link.Pkt
import com.robolink.link.UdpLink
import com.robolink.mavlink.FlightMode
import com.robolink.mavlink.FlightModes
import com.robolink.mavlink.MavEncoder
import com.robolink.mavlink.MavFrame
import com.robolink.mavlink.MavMsg
import com.robolink.mavlink.MavParser
import com.robolink.mavlink.VehicleState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint
import java.nio.ByteBuffer
import kotlin.math.abs

data class StatusMsg(val text: String, val severity: Int, val timeMs: Long)

data class GroundUi(
    val v: VehicleState = VehicleState(),
    val fcAlive: Boolean = false,
    val phone: PhoneStatus? = null,
    val linkOk: Boolean = false,
    val rttMs: Int = -1,
    val rxKbps: Int = 0,
    val remote: String = "",
    val videoFps: Int = 0,
    val videoW: Int = 1280,
    val videoH: Int = 720,
    val messages: List<StatusMsg> = emptyList(),
    val trackVersion: Int = 0,
)

class GroundViewModel(app: Application) : AndroidViewModel(app) {
    val prefs = Prefs(app)
    private val _ui = MutableStateFlow(GroundUi())
    val ui = _ui.asStateFlow()

    /** Vehicle path; touched on the main thread only. */
    val track = ArrayList<GeoPoint>()
    private var trackVersion = 0

    @Volatile private var vehicle = VehicleState()
    @Volatile private var phone: PhoneStatus? = null
    @Volatile private var rttMs = -1
    @Volatile private var rxKbps = 0
    @Volatile private var videoFps = 0
    @Volatile private var videoW = 1280
    @Volatile private var videoH = 720
    @Volatile private var lastAttitudeMs = 0L
    private var lastStreamReq = 0L
    private val messages = ArrayDeque<StatusMsg>()

    private val enc = MavEncoder()
    private val parser = MavParser(::onMav)
    private var udp: UdpLink? = null
    @Volatile private var lockedSys = -1
    @Volatile private var lockedComp = -1
    private var jobs: List<Job> = emptyList()

    val video = VideoReceiver(
        requestKey = { udp?.send(Pkt.KEYFRAME, ByteArray(0)) },
        onSize = { w, h -> videoW = w; videoH = h },
    )

    fun start() {
        if (udp != null) return
        udp = try {
            UdpLink(prefs.port, learnRemote = true, ::onPacket)
        } catch (e: Exception) {
            addMsg("לא ניתן לפתוח פורט ${prefs.port}: ${e.message}", 3); null
        }
        if (jobs.isEmpty()) {
            jobs = listOf(
                viewModelScope.launch { uiLoop() },
                viewModelScope.launch(Dispatchers.IO) { slowLoop() },
            )
        }
    }

    fun restart() {
        udp?.close()
        udp = null
        start()
    }

    fun setVideoSurface(s: Surface?) = video.setSurface(s)

    // ---------- incoming ----------

    private fun onPacket(type: Int, b: ByteBuffer) {
        when (type) {
            Pkt.MAV -> { val d = ByteArray(b.remaining()); b.get(d); parser.feed(d) }
            Pkt.VIDEO -> video.onChunk(b)
            Pkt.STATUS -> phone = PhoneStatus.decode(b)
            Pkt.PONG -> rttMs = (SystemClock.elapsedRealtime() - b.long).toInt()
        }
    }

    private fun onMav(f: MavFrame) {
        val now = SystemClock.elapsedRealtime()
        if (f.msgId == MavMsg.HEARTBEAT) {
            val type = f.u8(4)
            val ap = f.u8(5)
            if (ap == 8 || type == 6) return // not an autopilot (GCS, gimbal, camera…)
            if (lockedSys < 0) {
                lockedSys = f.sysId; lockedComp = f.compId
                addMsg("בקר טיסה זוהה (sysid ${f.sysId})", 6)
                requestStreams()
            }
            if (f.sysId != lockedSys || f.compId != lockedComp) return
            val armedNow = f.u8(6) and 0x80 != 0
            val v = vehicle
            if (v.lastHeartbeatMs != 0L && armedNow != v.armed) addMsg(if (armedNow) "חומש (ARMED)" else "נוטרל (DISARMED)", 4)
            vehicle = v.copy(lastHeartbeatMs = now, type = type, autopilot = ap, armed = armedNow,
                customMode = f.u32(0), systemStatus = f.u8(7))
            return
        }
        if (f.sysId != lockedSys) return
        if (f.msgId == MavMsg.STATUSTEXT) { addMsg(f.str(1, 50), f.u8(0)); return }
        if (f.msgId == MavMsg.COMMAND_ACK) { onAck(f.u16(0), f.u8(2)); return }
        if (f.compId != lockedComp) return
        val v = vehicle
        vehicle = when (f.msgId) {
            MavMsg.SYS_STATUS -> v.copy(
                batteryV = f.u16(14) / 1000f,
                batteryA = f.i16(16).let { if (it < 0) -1f else it / 100f },
                batteryPct = f.i8(30),
            )
            MavMsg.GPS_RAW_INT -> v.copy(
                gpsFix = f.u8(28), sats = f.u8(29).let { if (it == 255) 0 else it },
                hdop = f.u16(20).let { if (it == 65535) 0f else it / 100f },
            )
            MavMsg.ATTITUDE -> {
                lastAttitudeMs = now
                v.copy(rollDeg = Math.toDegrees(f.f32(4).toDouble()).toFloat(),
                    pitchDeg = Math.toDegrees(f.f32(8).toDouble()).toFloat(),
                    yawDeg = Math.toDegrees(f.f32(12).toDouble()).toFloat())
            }
            MavMsg.GLOBAL_POSITION_INT -> v.copy(
                lat = f.i32(4) / 1e7, lon = f.i32(8) / 1e7,
                altMsl = f.i32(12) / 1000f, altRel = f.i32(16) / 1000f,
                heading = f.u16(26).let { if (it == 65535) v.heading else it / 100 },
            )
            MavMsg.VFR_HUD -> v.copy(
                airSpeed = f.f32(0), groundSpeed = f.f32(4), climb = f.f32(12),
                heading = f.i16(16), throttle = f.u16(18),
            )
            else -> v
        }
    }

    private fun onAck(cmd: Int, result: Int) {
        val what = when (cmd) { 400 -> "חימוש/ניטרול"; 176 -> "החלפת מצב"; else -> "פקודה $cmd" }
        val res = when (result) {
            0 -> "התקבל"; 1 -> "נדחה זמנית"; 2 -> "נדחה"; 3 -> "לא נתמך"; 4 -> "נכשל"; 5 -> "בתהליך"; else -> "תוצאה $result"
        }
        addMsg("$what: $res", if (result == 0 || result == 5) 6 else 3)
    }

    private fun addMsg(text: String, severity: Int) {
        synchronized(messages) {
            messages.addLast(StatusMsg(text, severity, SystemClock.elapsedRealtime()))
            while (messages.size > 6) messages.removeFirst()
        }
    }

    // ---------- outgoing ----------

    private fun sendMav(bytes: ByteArray) = udp?.send(Pkt.MAV, bytes)

    private fun requestStreams() {
        if (lockedSys < 0) return
        lastStreamReq = SystemClock.elapsedRealtime()
        sendMav(enc.requestDataStream(lockedSys, lockedComp, 0, 4, true))   // all streams 4 Hz
        sendMav(enc.requestDataStream(lockedSys, lockedComp, 10, 15, true)) // EXTRA1 (attitude) 15 Hz
        sendMav(enc.requestDataStream(lockedSys, lockedComp, 6, 5, true))   // POSITION 5 Hz
    }

    private fun command(cmd: Int, vararg p: Float) {
        if (lockedSys < 0) { addMsg("אין חיבור לבקר טיסה", 4); return }
        sendMav(enc.commandLong(lockedSys, lockedComp, cmd, p))
    }

    fun arm(on: Boolean) = command(400, if (on) 1f else 0f)
    fun setMode(m: FlightMode) = command(176, 1f, m.p2, m.p3)
    fun rtl() = FlightModes.find(vehicle, "RTL", "RETURN", "SMART_RTL")?.let(::setMode)
    fun holdOrLand() = FlightModes.find(vehicle, "HOLD", "LAND", "LOITER")?.let(::setMode)

    // ---------- loops ----------

    private suspend fun slowLoop() {
        var lastRx = 0L
        var lastFrames = 0
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val u = udp
            if (u?.remote != null) {
                sendMav(enc.gcsHeartbeat())
                u.send(Pkt.PING, ByteBuffer.allocate(8).putLong(SystemClock.elapsedRealtime()).array())
                val now = SystemClock.elapsedRealtime()
                if (lockedSys >= 0 && now - lastAttitudeMs > 3000 && now - lastStreamReq > 5000) requestStreams()
            }
            val rx = u?.rxBytes?.get() ?: 0L
            rxKbps = ((rx - lastRx).coerceAtLeast(0) * 8 / 1000).toInt()
            lastRx = rx
            val fr = video.decodedFrames
            videoFps = (fr - lastFrames).coerceAtLeast(0)
            lastFrames = fr
            delay(1000)
        }
    }

    private suspend fun uiLoop() {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val now = SystemClock.elapsedRealtime()
            val v = vehicle
            if (v.hasPosition) {
                val last = track.lastOrNull()
                if (last == null || abs(last.latitude - v.lat) > 5e-6 || abs(last.longitude - v.lon) > 5e-6) {
                    track.add(GeoPoint(v.lat, v.lon))
                    if (track.size > 3000) track.removeAt(0)
                    trackVersion++
                }
            }
            val u = udp
            _ui.value = GroundUi(
                v = v,
                fcAlive = v.lastHeartbeatMs != 0L && now - v.lastHeartbeatMs < 3000,
                phone = phone,
                linkOk = u != null && now - u.lastRxMs < 2000,
                rttMs = rttMs,
                rxKbps = rxKbps,
                remote = u?.remote?.address?.hostAddress ?: "",
                videoFps = videoFps,
                videoW = videoW, videoH = videoH,
                messages = synchronized(messages) { messages.filter { now - it.timeMs < 20_000 } },
                trackVersion = trackVersion,
            )
            delay(50)
        }
    }

    override fun onCleared() {
        udp?.close()
        video.release()
    }
}
