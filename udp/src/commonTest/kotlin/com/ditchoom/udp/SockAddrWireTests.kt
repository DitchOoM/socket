@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.Test
import kotlin.test.assertEquals

/** The one sockaddr encoder and decoder, on every platform: golden bytes per OS layout, then round trips of the edge values. */
class SockAddrWireTests {
    private val linux = SockAddrLayout(header = SockAddrHeader.FamilyU16, afInet = 2, afInet6 = 10)
    private val bsd = SockAddrLayout(header = SockAddrHeader.LengthByte, afInet = 2, afInet6 = 30)
    private val windows = SockAddrLayout(header = SockAddrHeader.FamilyU16, afInet = 2, afInet6 = 23)

    private fun bytesOf(
        layout: SockAddrLayout,
        family: IpFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scopeId: Int = 0,
    ): List<Int> {
        val out = IntArray(SockAddrWire.STORAGE_SIZE) { -1 }
        val size = SockAddrWire.write(layout, family, port, hi, lo, scopeId) { at, byte -> out[at] = byte.toInt() and 0xFF }
        assertEquals(SockAddrWire.sizeOf(family), size)
        assertEquals(List(size) { true }, List(size) { out[it] >= 0 }, "every byte of the sockaddr is written, zeros too")
        assertEquals(-1, out[size], "nothing is written past the sockaddr")
        return out.take(size)
    }

    private val v4Tail = listOf(0x1F, 0x91, 192, 168, 1, 7) + List(8) { 0 } // port 8081, 192.168.1.7, sin_zero

    @Test
    fun goldenIpv4OnEveryLayout() {
        val lo = (192L shl 24) or (168L shl 16) or (1L shl 8) or 7L
        assertEquals(listOf(2, 0) + v4Tail, bytesOf(linux, IpFamily.V4, 8081, 0L, lo), "Linux: u16 family")
        assertEquals(listOf(2, 0) + v4Tail, bytesOf(windows, IpFamily.V4, 8081, 0L, lo), "Windows: u16 family")
        assertEquals(listOf(16, 2) + v4Tail, bytesOf(bsd, IpFamily.V4, 8081, 0L, lo), "BSD: sin_len then family")
    }

    @Test
    fun goldenIpv6OnEveryLayout() {
        val hi = 0x2001_0DB8_0000_0000L
        val lo = 0x0000_0000_0000_0001L
        val tail =
            listOf(0x1F, 0x91, 0, 0, 0, 0) + // port, flowinfo
                listOf(0x20, 0x01, 0x0D, 0xB8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1) +
                listOf(3, 0, 0, 0) // scope_id 3, host order (little-endian)
        assertEquals(listOf(10, 0) + tail, bytesOf(linux, IpFamily.V6, 8081, hi, lo, 3))
        assertEquals(listOf(23, 0) + tail, bytesOf(windows, IpFamily.V6, 8081, hi, lo, 3))
        assertEquals(listOf(28, 30) + tail, bytesOf(bsd, IpFamily.V6, 8081, hi, lo, 3))
    }

    private fun roundTrip(
        layout: SockAddrLayout,
        family: IpFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scopeId: Int,
    ) {
        val buffer = BufferFactory.Default.allocate(SockAddrWire.STORAGE_SIZE.bytes)
        val size = SockAddrWire.write(buffer, layout, family, port, hi, lo, scopeId)
        assertEquals(size, buffer.position())
        buffer.resetForRead()
        val u8 = { at: Int -> buffer[at].toInt() }
        assertEquals(if (family == IpFamily.V6) 6 else 4, SockAddrWire.familyOf(layout, u8))
        assertEquals(port, SockAddrWire.port(u8))
        if (family == IpFamily.V6) {
            assertEquals(hi, SockAddrWire.v6Hi(u8))
            assertEquals(lo, SockAddrWire.v6Lo(u8))
            assertEquals(scopeId, SockAddrWire.scopeId(u8))
        } else {
            assertEquals(lo and 0xFFFF_FFFFL, SockAddrWire.v4(u8))
        }
    }

    @Test
    fun edgeValuesRoundTripOnEveryLayout() {
        for (layout in listOf(linux, bsd, windows)) {
            for (port in listOf(0, 1, 255, 256, 4433, 32768, 65535)) {
                for (lo in listOf(0L, 1L, 0x7F00_0001L, 0xFFFF_FFFFL)) roundTrip(layout, IpFamily.V4, port, 0L, lo, 0)
                for ((hi, lo) in listOf(
                    0L to 1L,
                    Long.MIN_VALUE to Long.MAX_VALUE,
                    -1L to -1L,
                    0xFE80_0000_0000_0000UL.toLong() to 0x0102_0304_0506_0708L,
                )) {
                    for (scope in listOf(0, 1, 7, 0x0102_0304, -1)) roundTrip(layout, IpFamily.V6, port, hi, lo, scope)
                }
            }
        }
    }

    @Test
    fun aFamilyThatIsNeitherIsNotAnAddress() {
        for (layout in listOf(linux, bsd, windows)) {
            assertEquals(0, SockAddrWire.familyOf(layout) { 0 }, "AF_UNSPEC")
            assertEquals(0, SockAddrWire.familyOf(layout) { 0xFF }, "garbage")
        }
        // another OS's AF_INET6 is not this one's: BSD's 30 on a Linux layout is unknown, not IPv6
        assertEquals(0, SockAddrWire.familyOf(linux) { if (it == 0) 30 else 0 })
        assertEquals(6, SockAddrWire.familyOf(linux) { if (it == 0) 10 else 0 })
        assertEquals(6, SockAddrWire.familyOf(bsd) { if (it == 1) 30 else 0 })
        assertEquals(0, SockAddrWire.familyOf(bsd) { if (it == 1) 10 else 0 })
        assertEquals(6, SockAddrWire.familyOf(windows) { if (it == 0) 23 else 0 })
    }

    @Test
    fun aSignExtendedByteReadsTheSameAsItsLow8Bits() {
        val signed = { at: Int ->
            byteArrayOf(0, 0, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0xFF.toByte(), 0x01, 0xFF.toByte())[at].toInt()
        }
        assertEquals(0xFFFE, SockAddrWire.port(signed))
        assertEquals(0x80FF01FFL, SockAddrWire.v4(signed))
    }
}
