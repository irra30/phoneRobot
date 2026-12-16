package com.robolink.link

import com.robolink.air.Intrinsics
import com.robolink.air.MarkerGeometry
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.atan

class MavOutTest {
    companion object {
        // LANDING_TARGET, sysid 1, compid 191, seq 0, time 1700000000000000 µs,
        // angles 0.1 / -0.2 rad, distance 5 m, size 0.05 / 0.06 rad. tools/check_protocol.py rebuilds it in Python.
        const val VECTOR_LANDING_TARGET =
            "fd3b00000001bf95000000401e18240a0600cdcccc3dcdcc4cbe0000a040cdcc4c3d8fc2753d000c0000000000000000000000000000000000000000000000000000000002eff7"
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun landingTargetMatchesVector() {
        val m = MavOut(sysid = 1)
        assertEquals(VECTOR_LANDING_TARGET, hex(m.landingTarget(1700000000000000L, 0.1f, -0.2f, 5f, 0.05f, 0.06f)))
    }

    @Test fun sequenceIncrements() {
        val m = MavOut()
        val a = m.landingTarget(0, 0f, 0f, 0f, 0f, 0f)
        val b = m.landingTarget(0, 0f, 0f, 0f, 0f, 0f)
        assertEquals(0, a[4].toInt())
        assertEquals(1, b[4].toInt())
    }

    private val k = Intrinsics(fx = 1000f, fy = 1000f, cx = 640f, cy = 360f)

    /** A 100 px square centred on (u, v). */
    private fun square(u: Float, v: Float, half: Float = 50f) =
        floatArrayOf(u - half, v - half, u + half, v - half, u + half, v + half, u - half, v + half)

    @Test fun centredMarkerHasZeroAngles() {
        val t = MarkerGeometry.solve(square(640f, 360f), k, 0, 0.2f)
        assertEquals(0f, t.angleX, 1e-6f)
        assertEquals(0f, t.angleY, 1e-6f)
        // 100 px at f = 1000 px -> 0.1 rad wide -> a 0.2 m marker is 2 m away
        assertEquals(2f, t.distance, 1e-4f)
        assertEquals(atan(0.1f), t.sizeX, 1e-6f)
    }

    @Test fun offsetMarkerAngles() {
        // 200 px right, 100 px down of centre
        val t = MarkerGeometry.solve(square(840f, 460f), k, 0, 0f)
        assertEquals(atan(0.2f), t.angleX, 1e-6f)
        assertEquals(atan(0.1f), t.angleY, 1e-6f)
        assertEquals(0f, t.distance, 0f)
    }

    @Test fun rotationMovesTheNose() {
        // marker to the right in the raw image; display rotated 90° clockwise: it is now below (behind)
        val r90 = MarkerGeometry.solve(square(840f, 360f), k, 90, 0f)
        assertEquals(0f, r90.angleX, 1e-6f)
        assertEquals(atan(0.2f), r90.angleY, 1e-6f)
        val r180 = MarkerGeometry.solve(square(840f, 360f), k, 180, 0f)
        assertEquals(-atan(0.2f), r180.angleX, 1e-6f)
        val r270 = MarkerGeometry.solve(square(840f, 360f), k, 270, 0f)
        assertEquals(-atan(0.2f), r270.angleY, 1e-6f)
    }

    @Test fun intrinsicsFollowZoomAndCrop() {
        // 4000x3000 sensor, f = 3000 px, 16:9 output 1280x720 at 1x: width limited -> scale 0.32
        val a = MarkerGeometry.intrinsics(4000f, 3000f, 3000f, 3000f, 1f, 1280, 720)
        assertEquals(960f, a.fx, 1e-3f)
        assertEquals(640f, a.cx, 0f)
        // 2x zoom doubles the focal length
        val b = MarkerGeometry.intrinsics(4000f, 3000f, 3000f, 3000f, 2f, 1280, 720)
        assertEquals(1920f, b.fx, 1e-3f)
        // 4:3 output from a 16:9 sensor: height limited
        val c = MarkerGeometry.intrinsics(1920f, 1080f, 1500f, 1500f, 1f, 960, 720)
        assertEquals(1000f, c.fy, 1e-3f)
    }
}
