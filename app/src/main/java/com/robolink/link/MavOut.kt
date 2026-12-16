package com.robolink.link

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The few MAVLink v2 messages the phone itself writes to the flight controller (everything else is
 * forwarded raw). The phone identifies as the vehicle's onboard computer: [sysid] = the flight
 * controller's, component 191 (MAV_COMP_ID_ONBOARD_COMPUTER).
 */
class MavOut(@Volatile var sysid: Int = 1, private val compid: Int = 191) {
    private var seq = 0

    @Synchronized
    fun frame(msgId: Int, crcExtra: Int, payload: ByteArray): ByteArray {
        // v2 drops trailing zero bytes of the payload (at least one byte stays)
        var len = payload.size
        while (len > 1 && payload[len - 1].toInt() == 0) len--
        val out = ByteArray(10 + len + 2)
        out[0] = 0xFD.toByte()
        out[1] = len.toByte()
        out[2] = 0; out[3] = 0
        out[4] = seq.toByte()
        out[5] = sysid.toByte(); out[6] = compid.toByte()
        out[7] = msgId.toByte(); out[8] = (msgId shr 8).toByte(); out[9] = (msgId shr 16).toByte()
        System.arraycopy(payload, 0, out, 10, len)
        var crc = 0xffff
        for (k in 1 until 10 + len) crc = crcAcc(out[k].toInt() and 0xff, crc)
        crc = crcAcc(crcExtra, crc)
        out[10 + len] = crc.toByte(); out[11 + len] = (crc shr 8).toByte()
        seq = (seq + 1) and 0xff
        return out
    }

    /**
     * LANDING_TARGET (149) with angles only (position_valid = 0), as ArduPilot's PLND_TYPE = 1
     * (companion computer) expects: angleX > 0 = target right of centre, angleY > 0 = target behind
     * (below the image centre with the nose at the top), radians; distance in m (0 = unknown).
     */
    fun landingTarget(timeUs: Long, angleX: Float, angleY: Float, distance: Float, sizeX: Float, sizeY: Float): ByteArray {
        val p = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
        p.putLong(timeUs).putFloat(angleX).putFloat(angleY).putFloat(distance).putFloat(sizeX).putFloat(sizeY)
        p.put(0) // target_num
        p.put(MAV_FRAME_BODY_FRD.toByte())
        // extensions: x y z q[4] (unused), type, position_valid = 0
        p.position(58)
        p.put(LANDING_TARGET_TYPE_VISION_FIDUCIAL.toByte())
        p.put(0)
        return frame(LANDING_TARGET, LANDING_TARGET_CRC, p.array())
    }

    companion object {
        const val LANDING_TARGET = 149
        const val LANDING_TARGET_CRC = 200
        const val MAV_FRAME_BODY_FRD = 12
        const val LANDING_TARGET_TYPE_VISION_FIDUCIAL = 2

        fun crcAcc(b: Int, crc: Int): Int {
            var t = (b xor (crc and 0xff)) and 0xff
            t = (t xor (t shl 4)) and 0xff
            return ((crc ushr 8) xor (t shl 8) xor (t shl 3) xor (t ushr 4)) and 0xffff
        }
    }
}
