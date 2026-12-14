package com.robolink.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone and ground-station/gcs.py must sign identically. tools/check_protocol.py reads the
 * VECTOR_* constants below and checks that gcs.py produces the same bytes.
 */
class LinkAuthTest {
    companion object {
        const val VECTOR_KEY = "test-key"
        const val VECTOR_PACKET = "52 01 fe 09 00 ff be 00"
        const val VECTOR_GROUND = "5301fe0900ffbe0000060a24181e4000a2c880fc9333c1a7" // dir G, counter 1700000000000000
        const val VECTOR_AIR = "5301fe0900ffbe0000060a24181e4001e9c92bff15629e85"    // dir A, counter 1700000000000001
    }

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test fun matchesGroundStationVectors() {
        val a = LinkAuth(VECTOR_KEY)
        assertEquals(VECTOR_GROUND, a.signWith(hex(VECTOR_PACKET), LinkAuth.DIR_GROUND, 1700000000000000).hex())
        assertEquals(VECTOR_AIR, a.signWith(hex(VECTOR_PACKET), LinkAuth.DIR_AIR, 1700000000000001).hex())
    }

    @Test fun acceptsGroundPacketOnceAndRejectsReplay() {
        val rx = LinkAuth(VECTOR_KEY)
        val p = hex(VECTOR_GROUND)
        assertTrue(rx.verify(p.copyOf(), p.size, LinkAuth.DIR_GROUND))
        assertFalse("replay", rx.verify(p.copyOf(), p.size, LinkAuth.DIR_GROUND))
    }

    @Test fun rejectsWrongKeyDirectionOrTampering() {
        val p = hex(VECTOR_GROUND)
        assertFalse(LinkAuth("other").verify(p.copyOf(), p.size, LinkAuth.DIR_GROUND))
        assertFalse(LinkAuth(VECTOR_KEY).verify(p.copyOf(), p.size, LinkAuth.DIR_AIR))
        val t = p.copyOf(); t[3] = (t[3] + 1).toByte()
        assertFalse(LinkAuth(VECTOR_KEY).verify(t, t.size, LinkAuth.DIR_GROUND))
    }

    @Test fun rejectsPacketsOlderThanWindow() {
        val tx = LinkAuth(VECTOR_KEY)
        val rx = LinkAuth(VECTOR_KEY)
        val pkt = hex(VECTOR_PACKET)
        val new = tx.signWith(pkt, LinkAuth.DIR_GROUND, 10_000_000)
        val slightlyOld = tx.signWith(pkt, LinkAuth.DIR_GROUND, 9_000_000)
        val tooOld = tx.signWith(pkt, LinkAuth.DIR_GROUND, 4_000_000)
        assertTrue(rx.verify(new, new.size, LinkAuth.DIR_GROUND))
        assertTrue("reordered within 5 s", rx.verify(slightlyOld, slightlyOld.size, LinkAuth.DIR_GROUND))
        assertFalse(rx.verify(tooOld, tooOld.size, LinkAuth.DIR_GROUND))
    }

    @Test fun signedCountersIncrease() {
        val a = LinkAuth(VECTOR_KEY)
        val rx = LinkAuth(VECTOR_KEY)
        repeat(100) {
            val s = a.sign(hex(VECTOR_PACKET), LinkAuth.DIR_GROUND)
            assertTrue(rx.verify(s, s.size, LinkAuth.DIR_GROUND))
        }
    }

    @Test fun phoneStatusLayoutMatchesGroundStation() {
        // index.html decodeStatus reads appVersion at byte 61 when the body is >= 65 bytes
        val b = PhoneStatus(appVersion = 42).encode()
        assertEquals(65, b.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 42), b.copyOfRange(61, 65))
    }
}
