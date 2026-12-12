@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress
import com.ditchoom.udp.EncodedSockAddr
import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.SockAddrWire
import com.ditchoom.udp.SocketAddressCodec

/** The `sockaddr` layout of the operating system this process runs on. */
internal expect val hostSockAddrLayout: SockAddrLayout

/** Whether this key names no address: the wildcard a socket binds to listen on every interface. */
internal fun PathKey.isWildcard(): Boolean = hi == 0L && lo == 0L

/**
 * The address as text: dotted for IPv4, eight hexadecimal groups without leading zeros for IPv6, which is how
 * `java.net.Inet6Address` writes it, so a host compared as text reads the same on every platform.
 */
internal fun PathKey.hostLiteral(): String =
    when (family) {
        6 -> {
            val out = StringBuilder(IPV6_TEXT)
            for (group in 0 until IPV6_GROUPS) {
                val half = if (group < GROUPS_PER_HALF) hi else lo
                val shift = (GROUPS_PER_HALF - 1 - group % GROUPS_PER_HALF) * BITS_PER_GROUP
                if (group > 0) out.append(':')
                out.append(((half ushr shift) and GROUP_MASK).toString(HEX))
            }
            out.toString()
        }
        else ->
            "${(lo ushr 24) and BYTE_MASK}.${(lo ushr 16) and BYTE_MASK}.${(lo ushr 8) and BYTE_MASK}.${lo and BYTE_MASK}"
    }

internal fun PathKey.toSocketAddress(): SocketAddress = SocketAddress.ofLiteral(hostLiteral(), port)

/**
 * This address as a C `sockaddr` of [hostSockAddrLayout] in native memory from [factory], for quiche: what a
 * connection's peer and local addresses are handed as. A key of no family is written as IPv4.
 */
internal fun PathKey.encodeToNative(factory: BufferFactory): EncodedSockAddr {
    val v6 = family == 6
    val buffer = factory.allocate(SockAddrWire.sizeOf(v6).bytes)
    val size = SockAddrWire.write(buffer, hostSockAddrLayout, v6, port, hi, lo)
    buffer.resetForRead()
    val address = buffer.nativeMemoryAccess!!.nativeAddress.toLong()
    return EncodedSockAddr(buffer, address, size)
}

/**
 * The key of this resolved address (from `UdpSocket.resolve`), read from its `sockaddr` encoding: the port at bytes 2–3
 * and the address at 4 (IPv4) or 8 (IPv6), big-endian, in every layout. Built where a connection or a server starts,
 * never per datagram.
 */
internal fun SocketAddress.toPathKey(): PathKey {
    val codec = SocketAddressCodec(hostSockAddrLayout)
    val buffer = BufferFactory.Default.allocate(SockAddrWire.STORAGE_SIZE.bytes)
    codec.encode(buffer, this, EncodeContext.Empty)
    return pathKeyOf(hostSockAddrLayout) { buffer[it].toInt() }
}

private const val BYTE_MASK = 0xFFL
private const val IPV6_TEXT = 39
private const val IPV6_GROUPS = 8
private const val GROUPS_PER_HALF = 4
private const val BITS_PER_GROUP = 16
private const val GROUP_MASK = 0xFFFFL
private const val HEX = 16
