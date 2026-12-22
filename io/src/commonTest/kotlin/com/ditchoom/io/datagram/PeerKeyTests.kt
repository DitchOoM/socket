@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class PeerKeyTests {
    @Test
    fun keysCompareByValue() {
        assertEquals(PeerKey.v4(443, 0x7F000001L), PeerKey.v4(443, 0x7F000001L))
        assertEquals(PeerKey.v4(443, 0x7F000001L).hashCode(), PeerKey.v4(443, 0x7F000001L).hashCode())
        assertEquals(PeerKey.v6(1, 2L, 3L), PeerKey.v6(1, 2L, 3L))
    }

    @Test
    fun anyDifferingPartMakesDifferentKeys() {
        val base = PeerKey.v6(1, 2L, 3L)
        assertNotEquals(base, PeerKey.v6(9, 2L, 3L))
        assertNotEquals(base, PeerKey.v6(1, 9L, 3L))
        assertNotEquals(base, PeerKey.v6(1, 2L, 9L))
        assertNotEquals(PeerKey.v4(1, 3L), PeerKey.v6(1, 0L, 3L))
        assertNotEquals(PeerKey.Unknown, PeerKey.v4(0, 0L))
    }

    @Test
    fun keysAreMapKeys() {
        val table = mapOf(PeerKey.v4(1, 1L) to "a", PeerKey.v4(2, 1L) to "b")
        assertEquals("b", table[PeerKey.v4(2, 1L)])
    }

    @Test
    fun aScopeIdTellsApartOneLinkLocalAddressOnTwoInterfaces() {
        val onEn0 = PeerKey.v6(5353, 0xFE80L shl 48, 7L, scope = 4)
        val onEn1 = PeerKey.v6(5353, 0xFE80L shl 48, 7L, scope = 5)
        assertNotEquals(onEn0, onEn1)
        assertEquals(onEn0, PeerKey.v6(5353, 0xFE80L shl 48, 7L, scope = 4))
        assertEquals(onEn0.hashCode(), PeerKey.v6(5353, 0xFE80L shl 48, 7L, scope = 4).hashCode())
        assertEquals(4, onEn0.scope)
        assertEquals("b", mapOf(onEn0 to "a", onEn1 to "b")[onEn1])
    }

    @Test
    fun anIpv4MappedIpv6AddressIsTheIpv4KeyOfItsAddress() {
        val mapped = PeerKey.v6(443, 0L, 0xFFFF_C0A8_0102L, scope = 3)
        assertEquals(PeerKey.v4(443, 0xC0A80102L), mapped)
        assertEquals(PeerFamily.V4, mapped.family)
        assertEquals(0, mapped.scope)
        assertEquals(0xC0A80102u, mapped.ipv4)
        assertEquals(PeerKey.v4(443, 0xC0A80102L).hashCode(), mapped.hashCode())
    }

    @Test
    fun anAddressThatIsNotTheMappedPrefixStaysIpv6() {
        assertEquals(PeerFamily.V6, PeerKey.v6(1, 0L, 0xFFFE_C0A8_0102L).family)
        assertEquals(PeerFamily.V6, PeerKey.v6(1, 1L, 0xFFFF_C0A8_0102L).family)
        assertEquals(PeerFamily.V6, PeerKey.v6(1, 0L, 0x0001_FFFF_C0A8_0102L).family)
        assertEquals(PeerFamily.V6, PeerKey.v6(1, 0L, 1L).family, "::1 is the IPv6 loopback")
    }

    @Test
    fun anUnscopedKeyAndAnIpv4KeyHaveScopeZero() {
        assertEquals(0, PeerKey.v6(1, 2L, 3L).scope)
        assertEquals(PeerKey.v6(1, 2L, 3L), PeerKey.v6(1, 2L, 3L, scope = 0))
        assertEquals(0, PeerKey.v4(1, 3L).scope)
        assertEquals(0, PeerKey.Unknown.scope)
    }
}

class PeerKeyBitsTests {
    @Test
    fun anIpv4KeyIsTheAddressAsAOneBigEndianNumber() {
        val key = PeerKey.v4(3478, 0xC0A80102u)
        assertEquals(0xC0A80102u, key.ipv4, "192.168.1.2")
        assertEquals(0xC0A80102L, key.lo)
        assertEquals(0L, key.hi)
        assertEquals(PeerKey.v4(3478, 0xC0A80102L), key, "the UInt and Long forms agree")
        assertEquals(0x7F000001u, PeerKey.v4(1, 0x7F000001L).ipv4)
        assertEquals(0xFFFFFFFFu, PeerKey.v4(1, 0xFFFFFFFFL).ipv4)
    }

    @Test
    fun anIpv6KeyIsTwoNetworkOrderWords() {
        // 2001:db8::1 : the first eight bytes 20 01 0d b8 00 00 00 00, the last eight 00 .. 01.
        val key = PeerKey.v6(443, 0x20010DB800000000L, 1L)
        assertEquals(0x20010DB800000000uL, key.ipv6Hi)
        assertEquals(1uL, key.ipv6Lo)
        val high = PeerKey.v6(1, -1L, Long.MIN_VALUE)
        assertEquals(ULong.MAX_VALUE, high.ipv6Hi, "words are read as unsigned")
        assertEquals(0x8000000000000000uL, high.ipv6Lo)
    }

    @Test
    fun anAddressIsNeverReadOutOfTheWrongFamily() {
        assertFailsWith<IllegalStateException> { PeerKey.v6(1, 2L, 3L).ipv4 }
        assertFailsWith<IllegalStateException> { PeerKey.v4(1, 3L).ipv6Hi }
        assertFailsWith<IllegalStateException> { PeerKey.v4(1, 3L).ipv6Lo }
        assertFailsWith<IllegalStateException> { PeerKey.Unknown.ipv4 }
    }

    @Test
    fun aKeyOutOfRangeIsRefusedWhereItIsMade() {
        assertFailsWith<IllegalArgumentException> { PeerKey.v4(1, 0x1_0000_0000L) }
        assertFailsWith<IllegalArgumentException> { PeerKey.v4(1, -1L) }
        assertFailsWith<IllegalArgumentException> { PeerKey.v4(65536, 1L) }
        assertFailsWith<IllegalArgumentException> { PeerKey.v4(-1, 1u) }
        assertFailsWith<IllegalArgumentException> { PeerKey.v6(70000, 1L, 1L) }
        assertFailsWith<IllegalArgumentException> { PeerKey.v6(1, 1L, 1L, scope = -1) }
    }
}
