package com.robolink.link

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A UDP socket with a receive thread and a bounded send queue (old packets are dropped
 * instead of building latency when the network is slow).
 * learnRemote = true: reply to whoever last sent us a packet (ground side).
 */
class UdpLink(
    bindPort: Int,
    private val learnRemote: Boolean,
    private val onPacket: (type: Int, body: ByteBuffer) -> Unit,
) {
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(bindPort))
        try { sendBufferSize = 1 shl 20; receiveBufferSize = 1 shl 20 } catch (_: Exception) {}
    }

    @Volatile var remote: InetSocketAddress? = null
    @Volatile var lastRxMs = 0L; private set
    val rxBytes = AtomicLong()
    val txBytes = AtomicLong()
    @Volatile private var running = true

    private val sender = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1500),
        { r -> Thread(r, "udp-tx").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    init { thread(name = "udp-rx", isDaemon = true) { rxLoop() } }

    private fun rxLoop() {
        val buf = ByteArray(65536)
        val pkt = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                pkt.setLength(buf.size)
                socket.receive(pkt)
                val len = pkt.length
                if (len < 2 || buf[0] != Pkt.MAGIC) continue
                if (learnRemote) {
                    val sa = pkt.socketAddress as InetSocketAddress
                    if (remote != sa) remote = sa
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

    fun send(type: Int, body: ByteArray) {
        val pkt = ByteArray(body.size + 2)
        pkt[0] = Pkt.MAGIC
        pkt[1] = type.toByte()
        System.arraycopy(body, 0, pkt, 2, body.size)
        sendRaw(pkt)
    }

    fun sendRaw(pkt: ByteArray) {
        val r = remote ?: return
        if (!running) return
        try {
            sender.execute {
                try {
                    socket.send(DatagramPacket(pkt, pkt.size, r))
                    txBytes.addAndGet(pkt.size.toLong())
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    fun close() {
        running = false
        sender.shutdownNow()
        socket.close()
    }
}
