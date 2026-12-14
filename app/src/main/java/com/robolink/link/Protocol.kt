package com.robolink.link

import java.nio.ByteBuffer

/**
 * App-level UDP protocol between the robot phone (air) and the ground station.
 * Every datagram: [MAGIC][type][body...]
 */
object Pkt {
    const val MAGIC: Byte = 0x52
    const val MAV = 1        // raw MAVLink bytes, both directions
    const val VIDEO = 2      // H.264 chunk, air -> ground: frameId(i32) idx(u16) count(u16) flags(u8) data
    const val STATUS = 3     // PhoneStatus, air -> ground, 1 Hz
    const val PING = 4       // ground -> air, timestamp(i64)
    const val PONG = 5       // air -> ground, echoed timestamp
    const val KEYFRAME = 6   // ground -> air, request an I-frame
    const val CAMERA_CMD = 7 // ground -> air: op(u8) 1=select camera [len(u8) id], 2=zoom [f32], 3=torch [u8]
    const val CAMERA_INFO = 8 // air -> ground: current id, zoom, torch, camera list, then aiOn(u8) aiState(u8) aiMs(u16)
    const val DETECTIONS = 9  // air -> ground: w(u16) h(u16) ms(u16) count(u8) then x y w h (f32, 0..1) score(u8 %) label(len u8 + utf8)
    const val AI_CMD = 10     // ground -> air: enable(u8)
    const val VIDEO_CHUNK = 1180
}

data class PhoneStatus(
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val alt: Float = 0f,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val accuracy: Float = 0f,
    val hasFix: Boolean = false,
    val battery: Int = -1,
    val tempC: Float = 0f,
    val thermal: Int = 0,
    val fcConnected: Boolean = false,
    val videoOn: Boolean = false,
    val videoW: Int = 0,
    val videoH: Int = 0,
    val fps: Float = 0f,
    val kbps: Int = 0,
    val fcRxBytes: Long = 0,
    val appVersion: Int = 0,
) {
    fun encode(): ByteArray {
        val b = ByteBuffer.allocate(96)
        b.putDouble(lat).putDouble(lon).putFloat(alt).putFloat(speed).putFloat(bearing).putFloat(accuracy)
        b.put((if (hasFix) 1 else 0).toByte()).put(battery.toByte()).putFloat(tempC).put(thermal.toByte())
        b.put((if (fcConnected) 1 else 0).toByte()).put((if (videoOn) 1 else 0).toByte())
        b.putShort(videoW.toShort()).putShort(videoH.toShort()).putFloat(fps).putInt(kbps).putLong(fcRxBytes)
        b.putInt(appVersion)
        return b.array().copyOf(b.position())
    }

    companion object {
        fun decode(b: ByteBuffer) = PhoneStatus(
            lat = b.double, lon = b.double, alt = b.float, speed = b.float, bearing = b.float, accuracy = b.float,
            hasFix = b.get().toInt() != 0, battery = b.get().toInt(), tempC = b.float, thermal = b.get().toInt(),
            fcConnected = b.get().toInt() != 0, videoOn = b.get().toInt() != 0,
            videoW = b.short.toInt() and 0xffff, videoH = b.short.toInt() and 0xffff,
            fps = b.float, kbps = b.int, fcRxBytes = b.long,
            appVersion = if (b.remaining() >= 4) b.int else 0,
        )
    }
}
