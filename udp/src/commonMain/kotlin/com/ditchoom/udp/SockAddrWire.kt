package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The C `sockaddr_in` / `sockaddr_in6` byte layout, once. Every place that turns an address into sockaddr bytes or reads
 * them back (the datagram sockets' send targets, the QUIC engines' `recv_info`/`send_info`/`connect`, a Network.framework
 * connection's endpoints) goes through here, so the offsets and the three operating systems' differences are written in
 * one spot and tested in one spot:
 *
 * ```
 * IPv4, 16 bytes: family-field(2) port(2, big-endian) addr(4) zero(8)
 * IPv6, 28 bytes: family-field(2) port(2) flowinfo(4, 0) addr(16) scope_id(4, host order)
 * ```
 *
 * The family field is what [SockAddrLayout] says: `[len][family]` on BSD/Darwin, a host-order `u16` elsewhere, with
 * `AF_INET6` 10 on Linux, 30 on BSD and 23 on Windows. Every reader and writer here takes the byte source or sink as an
 * inline lambda, so the same code reads a `MemorySegment`, a K/N `CPointer`, a buffer or a storage struct and allocates
 * nothing per call; the per-datagram readers are `inline` for that reason.
 */
@ExperimentalDatagramApi
@InternalDatagramLoopApi
object SockAddrWire {
    /** `sizeof(sockaddr_in)`. */
    const val V4_SIZE: Int = 16

    /** `sizeof(sockaddr_in6)`. */
    const val V6_SIZE: Int = 28

    /** `sizeof(sockaddr_storage)`: room for either, on every supported OS. */
    const val STORAGE_SIZE: Int = 128

    /** Offset of the port, in network byte order, in both families. */
    const val PORT_AT: Int = 2

    /** Offset of `sin_addr`. */
    const val V4_AT: Int = 4

    /** Offset of `sin6_addr`. */
    const val V6_AT: Int = 8

    /** Offset of `sin6_scope_id`, in host byte order: it is an interface index, not something that travels. */
    const val V6_SCOPE_AT: Int = 24

    /** The family a sockaddr holds: 4, 6, or 0 for anything else. [u8] reads the byte at an offset (its low 8 bits count). */
    inline fun familyOf(
        layout: SockAddrLayout,
        u8: (Int) -> Int,
    ): Int {
        val b0 = u8(0) and 0xFF
        val b1 = u8(1) and 0xFF
        val family = if (layout.header == SockAddrHeader.LengthByte) b1 else b0 or (b1 shl 8)
        return when (family) {
            layout.afInet -> 4
            layout.afInet6 -> 6
            else -> 0
        }
    }

    /** The port of a sockaddr of either family. */
    inline fun port(u8: (Int) -> Int): Int = ((u8(PORT_AT) and 0xFF) shl 8) or (u8(PORT_AT + 1) and 0xFF)

    /** The IPv4 address, in the low 32 bits. */
    inline fun v4(u8: (Int) -> Int): Long = beUnsigned(V4_AT, 4, u8)

    /** The first 8 bytes of the IPv6 address, big-endian. */
    inline fun v6Hi(u8: (Int) -> Int): Long = beUnsigned(V6_AT, 8, u8)

    /** The last 8 bytes of the IPv6 address, big-endian. */
    inline fun v6Lo(u8: (Int) -> Int): Long = beUnsigned(V6_AT + 8, 8, u8)

    /** `sin6_scope_id`: the interface index of a scoped address, 0 when it has none. */
    inline fun scopeId(u8: (Int) -> Int): Int = hostInt(V6_SCOPE_AT, u8)

    /** The 4 bytes at [offset] in host byte order (little-endian on every supported host). */
    inline fun hostInt(
        offset: Int,
        u8: (Int) -> Int,
    ): Int {
        var value = 0
        for (i in 0 until 4) value = value or ((u8(offset + i) and 0xFF) shl (8 * i))
        return value
    }

    /** [bytes] bytes from [offset], big-endian, as one unsigned value (at most 8). */
    inline fun beUnsigned(
        offset: Int,
        bytes: Int,
        u8: (Int) -> Int,
    ): Long {
        var value = 0L
        for (i in offset until offset + bytes) value = (value shl 8) or (u8(i).toLong() and 0xFF)
        return value
    }

    /** Puts the low [bytes] bytes of [value] at [offset], big-endian (network order): an address or a port. */
    inline fun putBigEndian(
        offset: Int,
        bytes: Int,
        value: Long,
        put: (Int, Byte) -> Unit,
    ) {
        for (i in 0 until bytes) put(offset + i, ((value ushr (8 * (bytes - 1 - i))) and 0xFF).toByte())
    }

    /** Puts [value] at [offset] in host byte order (little-endian on every supported host): an interface index. */
    inline fun putHostInt(
        offset: Int,
        value: Int,
        put: (Int, Byte) -> Unit,
    ) {
        for (i in 0 until 4) put(offset + i, ((value ushr (8 * i)) and 0xFF).toByte())
    }

    /** The bytes of a sockaddr of the given family: 16 for IPv4, 28 for IPv6. */
    fun sizeOf(family: IpFamily): Int =
        when (family) {
            IpFamily.V4 -> V4_SIZE
            IpFamily.V6 -> V6_SIZE
        }

    /**
     * Writes the sockaddr of [layout] byte by byte through [put] (offset, value), every byte of it including the zeros,
     * and returns its size. [hi] and [lo] are the address as [PackedSocketAddress] holds it (IPv4 in the low 32 bits of
     * [lo]); [scopeId] is the interface index of a scoped IPv6 address, 0 when unscoped.
     */
    inline fun write(
        layout: SockAddrLayout,
        family: IpFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scopeId: Int,
        put: (Int, Byte) -> Unit,
    ): Int {
        val size = sizeOf(family)
        val v6 = family == IpFamily.V6
        val familyField = if (v6) layout.afInet6 else layout.afInet
        if (layout.header == SockAddrHeader.LengthByte) {
            put(0, size.toByte())
            put(1, familyField.toByte())
        } else {
            put(0, (familyField and 0xFF).toByte())
            put(1, ((familyField shr 8) and 0xFF).toByte())
        }
        putBigEndian(PORT_AT, 2, port.toLong(), put)
        if (v6) {
            for (i in 4 until V6_AT) put(i, 0) // sin6_flowinfo
            putBigEndian(V6_AT, 8, hi, put)
            putBigEndian(V6_AT + 8, 8, lo, put)
            putHostInt(V6_SCOPE_AT, scopeId, put)
        } else {
            putBigEndian(V4_AT, 4, lo, put)
            for (i in V4_AT + 4 until V4_SIZE) put(i, 0) // sin_zero
        }
        return size
    }

    /** [write] at [buffer]'s position, moving it past the sockaddr; returns its size. */
    fun write(
        buffer: WriteBuffer,
        layout: SockAddrLayout,
        family: IpFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scopeId: Int = 0,
    ): Int = write(layout, family, port, hi, lo, scopeId) { _, byte -> buffer.writeByte(byte) }
}
