@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun anUnscopedKeyAndAnIpv4KeyHaveScopeZero() {
        assertEquals(0, PeerKey.v6(1, 2L, 3L).scope)
        assertEquals(PeerKey.v6(1, 2L, 3L), PeerKey.v6(1, 2L, 3L, scope = 0))
        assertEquals(0, PeerKey.v4(1, 3L).scope)
        assertEquals(0, PeerKey.Unknown.scope)
    }
}
