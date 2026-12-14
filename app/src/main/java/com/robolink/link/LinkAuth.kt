package com.robolink.link

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.TreeSet
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Optional shared-key authentication of the UDP link (same algorithm in ground-station/gcs.py).
 *
 * Signed datagram:  [0x53][type][body][counter u64 BE][tag, 8 bytes]
 *   key     = SHA-256("robolink:" + passphrase)
 *   tag     = first 8 bytes of HMAC-SHA256(key, direction + datagram up to and including the counter)
 *   direction = 'A' (air -> ground) or 'G' (ground -> air), so a packet can't be reflected back.
 *   counter = sender's microsecond clock, strictly increasing.
 * A receiver accepts each counter once, and only if it is newer than (highest seen - 5 s): replays are dropped.
 */
class LinkAuth(passphrase: String) {
    companion object {
        const val SIGNED_MAGIC: Byte = 0x53
        const val TRAILER = 16
        const val WINDOW_US = 5_000_000L
        const val DIR_AIR: Byte = 'A'.code.toByte()
        const val DIR_GROUND: Byte = 'G'.code.toByte()

        fun deriveKey(passphrase: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("robolink:$passphrase".toByteArray(Charsets.UTF_8))
    }

    private val key = SecretKeySpec(deriveKey(passphrase), "HmacSHA256")
    private val txMac = Mac.getInstance("HmacSHA256").apply { init(key) }
    private val rxMac = Mac.getInstance("HmacSHA256").apply { init(key) }
    private var counter = 0L
    private var maxSeen = Long.MIN_VALUE
    private val seen = TreeSet<Long>()

    /** Signs an unsigned datagram [0x52][type][body]. */
    @Synchronized
    fun sign(pkt: ByteArray, dir: Byte): ByteArray {
        counter = maxOf(counter + 1, System.currentTimeMillis() * 1000)
        return signWith(pkt, dir, counter)
    }

    @Synchronized
    fun signWith(pkt: ByteArray, dir: Byte, ctr: Long): ByteArray {
        val n = pkt.size
        val out = ByteArray(n + TRAILER)
        System.arraycopy(pkt, 0, out, 0, n)
        out[0] = SIGNED_MAGIC
        ByteBuffer.wrap(out, n, 8).putLong(ctr)
        txMac.update(dir)
        txMac.update(out, 0, n + 8)
        System.arraycopy(txMac.doFinal(), 0, out, n + 8, 8)
        return out
    }

    /** Checks a signed datagram in buf[0 until len]; on success the caller uses buf[0 until len - TRAILER]. */
    @Synchronized
    fun verify(buf: ByteArray, len: Int, dir: Byte): Boolean {
        if (len < 2 + TRAILER || buf[0] != SIGNED_MAGIC) return false
        rxMac.update(dir)
        rxMac.update(buf, 0, len - 8)
        val tag = rxMac.doFinal().copyOf(8)
        if (!MessageDigest.isEqual(tag, buf.copyOfRange(len - 8, len))) return false
        val ctr = ByteBuffer.wrap(buf, len - TRAILER, 8).long
        if (maxSeen != Long.MIN_VALUE && ctr <= maxSeen - WINDOW_US) return false
        if (!seen.add(ctr)) return false
        if (ctr > maxSeen) maxSeen = ctr
        while (seen.isNotEmpty() && seen.first() <= maxSeen - WINDOW_US) seen.pollFirst()
        return true
    }
}
