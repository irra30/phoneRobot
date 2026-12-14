package com.robolink.ground

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Reassembles UDP chunks into H.264 frames and decodes them onto a Surface. */
class VideoReceiver(
    private val requestKey: () -> Unit,
    private val onSize: (Int, Int) -> Unit,
) {
    private class Partial(count: Int, val key: Boolean) {
        val parts = arrayOfNulls<ByteArray>(count)
        var got = 0
        var bytes = 0
    }

    private class Frame(val data: ByteArray, val key: Boolean)

    // --- reassembly (UDP rx thread) ---
    private val partials = HashMap<Int, Partial>()
    private var lastDone = -1
    @Volatile private var needKey = true
    private var lastKeyReq = 0L

    // --- decoding (own thread) ---
    private val queue = LinkedBlockingQueue<Frame>(30)
    @Volatile private var surface: Surface? = null
    @Volatile private var reset = false
    @Volatile private var running = true
    private var codec: MediaCodec? = null
    @Volatile var decodedFrames = 0; private set

    init { thread(name = "video-dec", isDaemon = true) { decodeLoop() } }

    fun onChunk(b: ByteBuffer) {
        val id = b.int
        val idx = b.short.toInt() and 0xffff
        val count = b.short.toInt() and 0xffff
        val key = b.get().toInt() and 1 != 0
        if (count == 0 || idx >= count) return

        if (lastDone >= 0 && id <= lastDone) {
            if (lastDone - id > 300) { // air side restarted
                lastDone = -1; partials.clear(); needKey = true
            } else return
        }
        val p = partials.getOrPut(id) { Partial(count, key) }
        if (idx >= p.parts.size || p.parts[idx] != null) return
        val d = ByteArray(b.remaining()); b.get(d)
        p.parts[idx] = d; p.got++; p.bytes += d.size

        if (p.got == p.parts.size) {
            partials.remove(id)
            val gap = lastDone >= 0 && id != lastDone + 1
            lastDone = id
            partials.keys.removeAll { it < id }
            if (gap && !p.key) needKey = true
            if (needKey && !p.key) { askKey(); return }
            if (p.key) needKey = false
            val out = ByteArray(p.bytes)
            var o = 0
            for (part in p.parts) { System.arraycopy(part!!, 0, out, o, part.size); o += part.size }
            if (!queue.offer(Frame(out, p.key))) { queue.clear(); needKey = true; askKey() }
        } else if (partials.size > 20) {
            partials.keys.removeAll { it < id - 10 }
        }
    }

    private fun askKey() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyReq > 400) { lastKeyReq = now; requestKey() }
    }

    fun setSurface(s: Surface?) {
        surface = s
        reset = true
        needKey = true
        if (s != null) askKey()
    }

    private fun decodeLoop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            if (reset) { releaseCodec(); queue.clear(); reset = false }
            val f = try { queue.poll(15, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
            if (f != null) {
                if (codec == null) {
                    val s = surface
                    if (s == null || !f.key) { if (s != null) askKey(); continue }
                    codec = createCodec(s)
                    if (codec == null) continue
                }
                try {
                    val c = codec!!
                    val idx = c.dequeueInputBuffer(20_000)
                    if (idx >= 0) {
                        val ib = c.getInputBuffer(idx)!!
                        ib.clear()
                        if (f.data.size <= ib.capacity()) {
                            ib.put(f.data)
                            c.queueInputBuffer(idx, 0, f.data.size, SystemClock.elapsedRealtimeNanos() / 1000, 0)
                        } else {
                            c.queueInputBuffer(idx, 0, 0, 0, 0)
                        }
                    }
                } catch (e: Exception) {
                    releaseCodec(); needKey = true; askKey()
                }
            }
            drain(info)
        }
        releaseCodec()
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        val c = codec ?: return
        try {
            while (true) {
                val i = c.dequeueOutputBuffer(info, 0)
                when {
                    i >= 0 -> { c.releaseOutputBuffer(i, true); decodedFrames++ }
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = c.outputFormat
                        var w = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        var h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                            w = fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                            h = fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                        }
                        onSize(w, h)
                    }
                    else -> break
                }
            }
        } catch (_: Exception) {
            releaseCodec(); needKey = true
        }
    }

    private fun createCodec(s: Surface): MediaCodec? {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        fun fmt(lowLatency: Boolean) = MediaFormat.createVideoFormat(mime, 1920, 1080).apply {
            if (lowLatency && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        for (ll in listOf(true, false)) {
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createDecoderByType(mime)
                c.configure(fmt(ll), s, null, 0)
                c.start()
                return c
            } catch (_: Exception) {
                try { c?.release() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun releaseCodec() {
        val c = codec ?: return
        codec = null
        try { c.stop() } catch (_: Exception) {}
        try { c.release() } catch (_: Exception) {}
    }

    fun release() {
        running = false
    }
}
