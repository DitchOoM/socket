package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.deterministic
import com.ditchoom.transport.ExperimentalDatagramApi
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SocketAddressCodec] on JVM/Android: byte-layout invariants against the host-OS layout, encode/decode
 * roundtrip, the packed-address derivation from an interned `InetAddress`, and the guard that only
 * `:udp` resolved addresses are encodable.
 */
@OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)
class SocketAddressCodecTests {
    private val layout = hostOsSockAddrLayout()
    private val codec = SocketAddressCodec(layout)

    private fun jvmAddr(
        ip: String,
        port: Int,
    ) = InternedJvmSocketAddress(InetSocketAddress(InetAddress.getByName(ip), port))

    private fun encodeToBytes(addr: SocketAddress): List<Int> {
        val size = if (addr.ip.family == IpFamily.V6) SOCKADDR_IN6_SIZE else SOCKADDR_IN_SIZE
        val buf = BufferFactory.deterministic().allocate(size.bytes)
        codec.encode(buf, addr, EncodeContext.Empty)
        buf.resetForRead()
        return (0 until size).map { buf.readByte().toInt() and 0xFF }
    }

    @Test
    fun ipv4_layout_port_and_address_bytes() {
        val bytes = encodeToBytes(jvmAddr("127.0.0.1", 8080))
        assertEquals(SOCKADDR_IN_SIZE, bytes.size)
        // family field
        if (layout.header == SockAddrHeader.LengthByte) {
            assertEquals(SOCKADDR_IN_SIZE, bytes[0]) // sin_len
            assertEquals(layout.afInet, bytes[1]) // single-byte family
        } else {
            assertEquals(layout.afInet, bytes[0]) // uint16 family, host order (LE)
            assertEquals(0, bytes[1])
        }
        // port 8080 = 0x1F90, network byte order
        assertEquals(0x1F, bytes[2])
        assertEquals(0x90, bytes[3])
        // address 127.0.0.1
        assertEquals(listOf(127, 0, 0, 1), bytes.subList(4, 8))
        // sin_zero
        assertEquals(List(8) { 0 }, bytes.subList(8, 16))
    }

    @Test
    fun ipv6_layout_family_and_address_bytes() {
        val bytes = encodeToBytes(jvmAddr("2001:db8::1", 443))
        assertEquals(SOCKADDR_IN6_SIZE, bytes.size)
        val af = if (layout.header == SockAddrHeader.LengthByte) bytes[1] else (bytes[0] or (bytes[1] shl 8))
        assertEquals(layout.afInet6, af)
        // port 443 = 0x01BB
        assertEquals(0x01, bytes[2])
        assertEquals(0xBB, bytes[3])
        // flowinfo zero
        assertEquals(List(4) { 0 }, bytes.subList(4, 8))
        // 2001:0db8:0000...:0001
        assertEquals(listOf(0x20, 0x01, 0x0d, 0xb8), bytes.subList(8, 12))
        assertEquals(0x01, bytes[23])
        // scope_id zero
        assertEquals(List(4) { 0 }, bytes.subList(24, 28))
    }

    @Test
    fun packed_address_derivation_from_inet() {
        val v4 = jvmAddr("127.0.0.1", 1).ip
        assertEquals(IpAddress.V4(0x7F000001), v4)
        val v6 = jvmAddr("2001:db8::1", 1).ip
        assertEquals(IpAddress.V6(0x20010db800000000uL.toLong(), 1L), v6)
    }

    @Test
    fun roundtrip_ipv4() {
        val buf = BufferFactory.deterministic().allocate(SOCKADDR_IN_SIZE.bytes)
        codec.encode(buf, jvmAddr("192.168.1.5", 5555), EncodeContext.Empty)
        buf.resetForRead()
        val decoded = codec.decode(buf, DecodeContext.Empty)
        assertEquals("192.168.1.5", decoded.ip.toString())
        assertEquals(5555, decoded.port.number)
        assertEquals(IpFamily.V4, decoded.ip.family)
    }

    @Test
    fun roundtrip_ipv6() {
        val buf = BufferFactory.deterministic().allocate(SOCKADDR_IN6_SIZE.bytes)
        codec.encode(buf, jvmAddr("2001:db8::1", 443), EncodeContext.Empty)
        buf.resetForRead()
        val decoded = codec.decode(buf, DecodeContext.Empty)
        assertEquals(443, decoded.port.number)
        assertEquals(IpFamily.V6, decoded.ip.family)
        // decoded host re-parses to the same address
        assertEquals(IpAddress("2001:db8::1"), decoded.ip)
    }

    @Test
    fun encodes_any_socketaddress_by_its_ip_and_port() {
        val common = SocketAddress(IpAddress("10.0.0.1"), Port(80)) // the common address, not the platform's
        val bytes = encodeToBytes(common)
        assertEquals(listOf(10, 0, 0, 1), bytes.subList(4, 8))
        assertEquals(listOf(0, 80), bytes.subList(2, 4))
    }

    @Test
    fun ipv6_roundtrip_host_reparses_equal() {
        val original = jvmAddr("2001:db8::1", 443)
        val buf = BufferFactory.deterministic().allocate(SOCKADDR_IN6_SIZE.bytes)
        codec.encode(buf, original, EncodeContext.Empty)
        buf.resetForRead()
        val decoded = codec.decode(buf, DecodeContext.Empty)
        // re-resolving the decoded numeric host through the JVM yields the same interned endpoint
        val reInterned = jvmAddr(decoded.ip.toString(), decoded.port.number)
        assertTrue(original == reInterned)
    }
}
