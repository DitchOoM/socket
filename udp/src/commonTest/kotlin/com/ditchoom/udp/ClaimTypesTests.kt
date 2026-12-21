@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The two value types a claim is made of: which first bytes, and from which senders. */
class ClaimTypesTests {
    private val a = SocketAddress(IpAddress("192.0.2.1"), Port(1))
    private val b = SocketAddress(IpAddress("192.0.2.2"), Port(2))

    @Test
    fun aRangeHoldsExactlyItsBytes() {
        val dtls = (FirstBytes.of(20, 63) as FirstBytes.Made.Ok).bytes
        for (value in 0..255) assertEquals(value in 20..63, value in dtls, "byte $value")
        assertEquals(44, dtls.size)
        assertFalse(-1 in dtls)
        assertFalse(256 in dtls)
    }

    @Test
    fun setsAddAndIntersectAcrossWordBoundaries() {
        val quic = (FirstBytes.of(64, 127) as FirstBytes.Made.Ok).bytes + (FirstBytes.of(192, 255) as FirstBytes.Made.Ok).bytes
        assertEquals(128, quic.size)
        assertEquals((FirstBytes.of(64, 79) as FirstBytes.Made.Ok).bytes, quic intersect (FirstBytes.of(0, 79) as FirstBytes.Made.Ok).bytes)
        assertTrue(((FirstBytes.of(0, 63) as FirstBytes.Made.Ok).bytes intersect quic).isEmpty)
        assertEquals(FirstBytes.matching { it in 64..127 || it in 192..255 }, quic, "equal sets are equal however built")
        assertEquals("FirstBytes(64..127, 192..255)", quic.toString())
        assertEquals(
            "FirstBytes(7, 9..10)",
            (
                (FirstBytes.of(7, 7) as FirstBytes.Made.Ok).bytes +
                    (FirstBytes.of(9, 10) as FirstBytes.Made.Ok).bytes
            ).toString(),
        )
        assertEquals("FirstBytes()", FirstBytes.None.toString())
    }

    @Test
    fun aMatchingSetIsWhatTheFunctionSays() {
        val rtp = FirstBytes.matching { (it shr 6) == 2 }
        assertEquals((FirstBytes.of(128, 191) as FirstBytes.Made.Ok).bytes, rtp)
    }

    @Test
    fun aRangeOutsideTheByteIsRefusedAndAReversedOneIsEmpty() {
        assertEquals(-1, assertIs<FirstBytes.Made.FirstOutOfRange>(FirstBytes.of(-1, 3)).given)
        assertEquals(256, assertIs<FirstBytes.Made.FirstOutOfRange>(FirstBytes.of(256, 300)).given)
        assertEquals(256, assertIs<FirstBytes.Made.LastOutOfRange>(FirstBytes.of(3, 256)).given)
        assertEquals(-1, assertIs<FirstBytes.Made.LastOutOfRange>(FirstBytes.of(3, -1)).given)
        assertTrue(FirstBytes.of(0, 255) is FirstBytes.Made.Ok)
        assertTrue((FirstBytes.of(4, 3) as FirstBytes.Made.Ok).bytes.isEmpty, "a reversed range is empty, as a Kotlin range is")
    }

    @Test
    fun sourcesAdmitAndOverlapAsTheirSetsSay() {
        val only = ClaimSources.Only(setOf(a))
        val except = ClaimSources.AnyExcept(setOf(a))
        assertTrue(ClaimSources.Anyone.admits(b))
        assertTrue(only.admits(a))
        assertFalse(only.admits(b))
        assertFalse(except.admits(a))
        assertTrue(except.admits(b))

        assertFalse(only.overlaps(except), "a relay set and everyone but it share no sender")
        assertFalse(except.overlaps(only))
        assertTrue(only.overlaps(ClaimSources.Only(setOf(a, b))))
        assertFalse(only.overlaps(ClaimSources.Only(setOf(b))))
        assertTrue(only.overlaps(ClaimSources.AnyExcept(setOf(b))))
        assertTrue(except.overlaps(ClaimSources.AnyExcept(setOf(b))), "everyone but a and everyone but b share everyone else")
        assertTrue(ClaimSources.Anyone.overlaps(only))
        assertTrue(only.overlaps(ClaimSources.Anyone))
        assertFalse(ClaimSources.Anyone.overlaps(ClaimSources.Only(emptySet())), "no sender is in an empty set")
        assertTrue(ClaimSources.Anyone.overlaps(ClaimSources.Anyone))
    }
}
