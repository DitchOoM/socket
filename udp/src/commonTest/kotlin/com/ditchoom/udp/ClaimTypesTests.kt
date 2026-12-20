@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The two value types a claim is made of: which first bytes, and from which senders. */
class ClaimTypesTests {
    private val a = SocketAddress(IpAddress("192.0.2.1"), Port(1))
    private val b = SocketAddress(IpAddress("192.0.2.2"), Port(2))

    @Test
    fun aRangeHoldsExactlyItsBytes() {
        val dtls = FirstBytes.range(20, 63)
        for (value in 0..255) assertEquals(value in 20..63, value in dtls, "byte $value")
        assertEquals(44, dtls.size)
        assertFalse(-1 in dtls)
        assertFalse(256 in dtls)
    }

    @Test
    fun setsAddAndIntersectAcrossWordBoundaries() {
        val quic = FirstBytes.range(64, 127) + FirstBytes.range(192, 255)
        assertEquals(128, quic.size)
        assertEquals(FirstBytes.range(64, 79), quic intersect FirstBytes.range(0, 79))
        assertTrue((FirstBytes.range(0, 63) intersect quic).isEmpty)
        assertEquals(FirstBytes.matching { it in 64..127 || it in 192..255 }, quic, "equal sets are equal however built")
        assertEquals("FirstBytes(64..127, 192..255)", quic.toString())
        assertEquals("FirstBytes(7, 9..10)", (FirstBytes.range(7, 7) + FirstBytes.range(9, 10)).toString())
        assertEquals("FirstBytes()", FirstBytes.None.toString())
    }

    @Test
    fun aMatchingSetIsWhatTheFunctionSays() {
        val rtp = FirstBytes.matching { (it shr 6) == 2 }
        assertEquals(FirstBytes.range(128, 191), rtp)
    }

    @Test
    fun aRangeOutsideTheByteIsRefusedAndAReversedOneIsEmpty() {
        assertEquals("first byte", assertFailsWith<ClaimValueOutOfRange> { FirstBytes.range(-1, 3) }.what)
        assertEquals(256, assertFailsWith<ClaimValueOutOfRange> { FirstBytes.range(3, 256) }.value)
        assertTrue(FirstBytes.range(4, 3).isEmpty, "a reversed range is empty, as a Kotlin range is")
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
