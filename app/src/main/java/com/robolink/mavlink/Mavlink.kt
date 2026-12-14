package com.robolink.mavlink

import java.nio.ByteBuffer
import java.nio.ByteOrder

object MavMsg {
    const val HEARTBEAT = 0
    const val SYS_STATUS = 1
    const val SET_MODE = 11
    const val GPS_RAW_INT = 24
    const val ATTITUDE = 30
    const val GLOBAL_POSITION_INT = 33
    const val REQUEST_DATA_STREAM = 66
    const val VFR_HUD = 74
    const val COMMAND_LONG = 76
    const val COMMAND_ACK = 77
    const val STATUSTEXT = 253

    val CRC_EXTRA = mapOf(
        HEARTBEAT to 50, SYS_STATUS to 124, SET_MODE to 89, GPS_RAW_INT to 24,
        ATTITUDE to 39, GLOBAL_POSITION_INT to 104, REQUEST_DATA_STREAM to 148,
        VFR_HUD to 20, COMMAND_LONG to 152, COMMAND_ACK to 143, STATUSTEXT to 83,
    )
}

object X25 {
    fun acc(b: Int, crc: Int): Int {
        var t = (b xor (crc and 0xff)) and 0xff
        t = (t xor (t shl 4)) and 0xff
        return ((crc ushr 8) xor (t shl 8) xor (t shl 3) xor (t ushr 4)) and 0xffff
    }

    fun crc(data: ByteArray, off: Int, len: Int, init: Int = 0xffff): Int {
        var c = init
        for (i in off until off + len) c = acc(data[i].toInt() and 0xff, c)
        return c
    }
}

class MavFrame(val msgId: Int, val sysId: Int, val compId: Int, payload: ByteArray) {
    // MAVLink 2 truncates trailing zero bytes, so pad back to full size.
    private val b: ByteBuffer = ByteBuffer.wrap(payload.copyOf(255)).order(ByteOrder.LITTLE_ENDIAN)
    fun u8(o: Int) = b.get(o).toInt() and 0xff
    fun i8(o: Int) = b.get(o).toInt()
    fun u16(o: Int) = b.getShort(o).toInt() and 0xffff
    fun i16(o: Int) = b.getShort(o).toInt()
    fun i32(o: Int) = b.getInt(o)
    fun u32(o: Int) = b.getInt(o).toLong() and 0xffffffffL
    fun f32(o: Int) = b.getFloat(o)
    fun str(o: Int, len: Int): String {
        val a = ByteArray(len) { b.get(o + it) }
        val end = a.indexOf(0).let { if (it < 0) len else it }
        return String(a, 0, end, Charsets.UTF_8)
    }
}

/** Stream parser for MAVLink v1 + v2. Only messages listed in CRC_EXTRA are verified and emitted. */
class MavParser(private val onFrame: (MavFrame) -> Unit) {
    private val buf = ByteArray(16384)
    private var n = 0

    fun feed(data: ByteArray) {
        var o = 0
        while (o < data.size) {
            val k = minOf(data.size - o, buf.size - n)
            System.arraycopy(data, o, buf, n, k)
            n += k; o += k
            process()
            if (n == buf.size) n = 0
        }
    }

    private fun u(i: Int) = buf[i].toInt() and 0xff

    private fun process() {
        var i = 0
        while (true) {
            while (i < n && buf[i] != 0xFE.toByte() && buf[i] != 0xFD.toByte()) i++
            if (i >= n) break
            val v2 = buf[i] == 0xFD.toByte()
            val hdr = if (v2) 10 else 6
            if (n - i < hdr) break
            val plen = u(i + 1)
            val sig = if (v2 && (u(i + 2) and 1) != 0) 13 else 0
            val total = hdr + plen + 2 + sig
            if (n - i < total) break
            val sys: Int; val comp: Int; val msgId: Int
            if (v2) {
                sys = u(i + 5); comp = u(i + 6); msgId = u(i + 7) or (u(i + 8) shl 8) or (u(i + 9) shl 16)
            } else {
                sys = u(i + 3); comp = u(i + 4); msgId = u(i + 5)
            }
            val extra = MavMsg.CRC_EXTRA[msgId]
            if (extra == null) { i += total; continue }
            val crc = X25.acc(extra, X25.crc(buf, i + 1, hdr - 1 + plen))
            val rx = u(i + hdr + plen) or (u(i + hdr + plen + 1) shl 8)
            if (crc != rx) { i += 1; continue }
            onFrame(MavFrame(msgId, sys, comp, buf.copyOfRange(i + hdr, i + hdr + plen)))
            i += total
        }
        if (i > 0) {
            System.arraycopy(buf, i, buf, 0, n - i)
            n -= i
        }
    }
}

private fun ByteBuffer.u8(v: Int): ByteBuffer = put(v.toByte())

/** Encodes MAVLink v1 frames as a ground station (sysid 255, compid 190). */
class MavEncoder(private val sysId: Int = 255, private val compId: Int = 190) {
    private var seq = 0

    @Synchronized
    fun frame(msgId: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        out[0] = 0xFE.toByte(); out[1] = payload.size.toByte(); out[2] = seq.toByte()
        out[3] = sysId.toByte(); out[4] = compId.toByte(); out[5] = msgId.toByte()
        seq = (seq + 1) and 0xff
        System.arraycopy(payload, 0, out, 6, payload.size)
        val crc = X25.acc(MavMsg.CRC_EXTRA.getValue(msgId), X25.crc(out, 1, 5 + payload.size))
        out[6 + payload.size] = (crc and 0xff).toByte()
        out[7 + payload.size] = (crc ushr 8).toByte()
        return out
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /** type=GCS(6), autopilot=INVALID(8), state=ACTIVE(4) */
    fun gcsHeartbeat() = frame(MavMsg.HEARTBEAT, le(9).putInt(0).u8(6).u8(8).u8(0).u8(4).u8(3).array())

    fun commandLong(ts: Int, tc: Int, cmd: Int, p: FloatArray): ByteArray {
        val b = le(33)
        for (i in 0 until 7) b.putFloat(p.getOrElse(i) { 0f })
        b.putShort(cmd.toShort()).u8(ts).u8(tc).u8(0)
        return frame(MavMsg.COMMAND_LONG, b.array())
    }

    fun requestDataStream(ts: Int, tc: Int, streamId: Int, rateHz: Int, start: Boolean) =
        frame(MavMsg.REQUEST_DATA_STREAM,
            le(6).putShort(rateHz.toShort()).u8(ts).u8(tc).u8(streamId).u8(if (start) 1 else 0).array())
}
