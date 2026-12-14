package com.robolink.link

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The robot phone's UDP socket: a receive thread and a send thread with two queues.
 * Everything except video (MAVLink, status, camera info…) goes out first, so a burst of
 * video can never delay or push out flight-controller traffic. When the video queue is full,
 * video is dropped instead of building latency.
 * With [auth], every packet is signed and only correctly signed packets are accepted.
 */
class UdpLink(
    bindPort: Int,
    private val auth: LinkAuth?,
    private val onPacket: (type: Int, body: ByteBuffer) -> Unit,
) {
    companion object { const val VIDEO_QUEUE = 400 }

    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(bindPort))
        try { sendBufferSize = 1 shl 20; receiveBufferSize = 1 shl 20 } catch (_: Exception) {}
    }

    @Volatile var remote: InetSocketAddress? = null
    @Volatile var lastRxMs = 0L; private set
    val rxBytes = AtomicLong()
    val txBytes = AtomicLong()
    /** Packets dropped because their signature was wrong or missing (or signed while we have no key). */
    val rejected = AtomicLong()
    @Volatile private var running = true

    private val urgent = ArrayBlockingQueue<ByteArray>(512)
    private val video = ArrayBlockingQueue<ByteArray>(VIDEO_QUEUE)
    private val pending = Semaphore(0)

    init {
        thread(name = "udp-rx", isDaemon = true) { rxLoop() }
        thread(name = "udp-tx", isDaemon = true, priority = Thread.MAX_PRIORITY) { txLoop() }
    }

    /** Video chunks waiting to be sent. */
    val videoBacklog get() = video.size

    private fun rxLoop() {
        val buf = ByteArray(65536)
        val pkt = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                pkt.setLength(buf.size)
                socket.receive(pkt)
                var len = pkt.length
                if (len < 2) continue
                val a = auth
                if (a != null) {
                    if (!a.verify(buf, len, LinkAuth.DIR_GROUND)) { rejected.incrementAndGet(); continue }
                    len -= LinkAuth.TRAILER
                } else if (buf[0] != Pkt.MAGIC) {
                    if (buf[0] == LinkAuth.SIGNED_MAGIC) rejected.incrementAndGet()
                    continue
                }
                lastRxMs = SystemClock.elapsedRealtime()
                rxBytes.addAndGet(len.toLong())
                try {
                    onPacket(buf[1].toInt(), ByteBuffer.wrap(buf, 2, len - 2).slice())
                } catch (_: Exception) { /* malformed packet */ }
            } catch (e: Exception) {
                if (!running) break
            }
        }
    }

    private fun txLoop() {
        while (running) {
            try { pending.acquire() } catch (_: InterruptedException) { break }
            val p = urgent.poll() ?: video.poll() ?: continue
            val r = remote ?: continue
            val out = auth?.sign(p, LinkAuth.DIR_AIR) ?: p
            try {
                socket.send(DatagramPacket(out, out.size, r))
                txBytes.addAndGet(out.size.toLong())
            } catch (_: Exception) {}
        }
    }

    fun send(type: Int, body: ByteArray) {
        val pkt = ByteArray(body.size + 2)
        pkt[0] = Pkt.MAGIC
        pkt[1] = type.toByte()
        System.arraycopy(body, 0, pkt, 2, body.size)
        enqueue(pkt, urgent)
    }

    /** A complete video datagram [MAGIC][VIDEO][chunk]; returns false if it was dropped. */
    fun sendVideo(pkt: ByteArray): Boolean = enqueue(pkt, video)

    private fun enqueue(pkt: ByteArray, q: ArrayBlockingQueue<ByteArray>): Boolean {
        if (!running || remote == null) return false
        if (!q.offer(pkt)) return false
        pending.release()
        return true
    }

    fun close() {
        running = false
        pending.release()
        socket.close()
    }
}
