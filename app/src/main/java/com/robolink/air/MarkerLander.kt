package com.robolink.air

import android.media.Image
import android.os.SystemClock
import com.robolink.link.MavOut
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Dictionary
import org.opencv.objdetect.Objdetect
import java.nio.ByteBuffer

/**
 * Precision landing: finds an ArUco marker (DICT_4X4_50) in the camera's analysis frames and sends
 * LANDING_TARGET to the flight controller (ArduPilot PLND_TYPE = 1), at most [maxFps] times a second.
 * Runs on the phone so it keeps working if the Wi-Fi link drops (e.g. RTL after a failsafe).
 * [toFc] gets MAVLink frames for the flight controller, [toGround] MARKER packet bodies.
 */
class MarkerLander(
    private val toFc: (ByteArray) -> Unit,
    private val toGround: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    private val maxFps: Int = 15,
) {
    @Volatile var enabled = false
    @Volatile var markerId = 0          // -1 = any (the largest one seen)
    @Volatile var sizeMm = 200
    @Volatile var rotation = 0
    val mav = MavOut()

    /** 0 = not loaded yet, 1 = ready, 2 = OpenCV failed to load. */
    @Volatile var state = 0; private set
    @Volatile var lastMs = 0; private set
    @Volatile var sent = 0L; private set
    @Volatile var lastFoundMs = 0L; private set
    @Volatile var lastTarget: MarkerTarget? = null; private set
    @Volatile var lastReportMs = 0L; private set

    private var detector: ArucoDetector? = null
    private var dict: Dictionary? = null
    private var gray: Mat? = null
    private var buf = ByteArray(0)
    private var lastRun = 0L
    private var bits = 0
    private var bitsFor = Int.MIN_VALUE

    private fun load(): ArucoDetector? {
        if (state == 2) return null
        detector?.let { return it }
        return try {
            if (!OpenCVLoader.initLocal()) throw IllegalStateException("initLocal")
            val d = Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50)
            val p = DetectorParameters()
            p.set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX)
            dict = d
            ArucoDetector(d, p).also { detector = it; state = 1 }
        } catch (e: Throwable) {
            state = 2
            onError("נחיתה מדויקת: טעינת OpenCV נכשלה – ${e.message}")
            null
        }
    }

    /** The 4x4 pattern of [id] (bit r*4+c set = white cell), for printing the marker on the ground. */
    private fun markerBits(id: Int): Int {
        if (id == bitsFor) return bits
        val d = dict ?: return 0
        val img = Mat()
        try {
            Objdetect.generateImageMarker(d, id.coerceIn(0, 49), 6, img, 1)
            var b = 0
            for (r in 0 until 4) for (c in 0 until 4) {
                if (img.get(r + 1, c + 1)[0] > 127) b = b or (1 shl (r * 4 + c))
            }
            bits = b; bitsFor = id
        } catch (_: Throwable) {
        } finally { img.release() }
        return bits
    }

    fun process(img: Image, k: Intrinsics?) {
        if (!enabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRun < 1000L / maxFps) return
        lastRun = now
        val det = load() ?: return
        val w = img.width
        val h = img.height
        val g = gray?.takeIf { it.cols() == w && it.rows() == h }
            ?: Mat(h, w, CvType.CV_8UC1).also { gray?.release(); gray = it; buf = ByteArray(w * h) }
        copyY(img, w, h)
        g.put(0, 0, buf)

        val t0 = SystemClock.elapsedRealtime()
        val corners = ArrayList<Mat>()
        val ids = Mat()
        var best: FloatArray? = null
        var bestId = -1
        try {
            det.detectMarkers(g, corners, ids)
            var bestPerim = 0f
            for (i in corners.indices) {
                val id = ids.get(i, 0)[0].toInt()
                if (markerId >= 0 && id != markerId) continue
                val c = FloatArray(8)
                corners[i].get(0, 0, c)
                var perim = 0f
                for (j in 0 until 4) {
                    val n = (j + 1) % 4
                    perim += kotlin.math.hypot(c[n * 2] - c[j * 2], c[n * 2 + 1] - c[j * 2 + 1])
                }
                if (perim > bestPerim) { bestPerim = perim; best = c; bestId = id }
            }
        } finally {
            corners.forEach { it.release() }
            ids.release()
        }
        lastMs = (SystemClock.elapsedRealtime() - t0).toInt()

        val c = best
        var target: MarkerTarget? = null
        if (c != null && k != null) {
            val t = MarkerGeometry.solve(c, k, rotation, sizeMm / 1000f)
            target = t
            lastFoundMs = now
            toFc(mav.landingTarget(img.timestamp / 1000, t.angleX, t.angleY, t.distance, t.sizeX, t.sizeY))
            sent++
        }
        lastTarget = target
        report(if (c != null) Found(bestId, w, h, c, target) else null)
    }

    private class Found(val id: Int, val w: Int, val h: Int, val corners: FloatArray, val target: MarkerTarget?)

    /** 1 Hz from the service: keeps the ground informed while disabled or while no frames arrive. */
    fun reportIfIdle() {
        if (SystemClock.elapsedRealtime() - lastReportMs > 900) report(null)
    }

    private fun report(f: Found?) {
        lastReportMs = SystemClock.elapsedRealtime()
        val b = ByteBuffer.allocate(80)
        b.put((if (enabled) 1 else 0).toByte()).put(state.toByte()).putShort(lastMs.coerceAtMost(65535).toShort())
        b.putShort(markerId.toShort()).putShort(sizeMm.toShort()).putShort(rotation.toShort())
        b.putShort((if (state == 1) markerBits(if (markerId >= 0) markerId else 0) else 0).toShort())
        b.putInt(sent.toInt())
        if (f == null) b.put(0) else {
            b.put(1).putShort(f.id.toShort()).putShort(f.w.toShort()).putShort(f.h.toShort())
            for (i in 0 until 4) { b.putFloat(f.corners[i * 2] / f.w); b.putFloat(f.corners[i * 2 + 1] / f.h) }
            val t = f.target
            b.putFloat(t?.angleX ?: 0f).putFloat(t?.angleY ?: 0f).putFloat(t?.distance ?: 0f)
        }
        toGround(b.array().copyOf(b.position()))
    }

    private fun copyY(img: Image, w: Int, h: Int) {
        val p = img.planes[0]
        val yb: ByteBuffer = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        if (ps == 1) {
            for (j in 0 until h) { yb.position(j * rs); yb.get(buf, j * w, w) }
        } else {
            for (j in 0 until h) for (i in 0 until w) buf[j * w + i] = yb.get(j * rs + i * ps)
        }
    }

    fun close() {
        gray?.release(); gray = null
    }
}
