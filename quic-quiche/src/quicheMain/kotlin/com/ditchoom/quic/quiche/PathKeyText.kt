@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.EncodedSockAddr
import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.SockAddrWire
import com.ditchoom.udp.SocketAddressCodec

/** The `sockaddr` layout of the operating system this process runs on. */
internal expect val hostSockAddrLayout: SockAddrLayout

/** Whether this key names no address: the wildcard a socket binds to listen on every interface. */
internal fun PathKey.isWildcard(): Boolean = hi == 0L && lo == 0L

/** The address as text, in the one form [IpAddress] prints: dotted for IPv4, RFC 5952 for IPv6. */
internal fun PathKey.hostLiteral(): String = toIpAddress().toString()

internal fun PathKey.toSocketAddress(): SocketAddress = SocketAddress(toIpAddress(), Port(port))

/** The address of this key, as a number: IPv6 for family 6, otherwise IPv4 (a key of no family reads as `0.0.0.0`). */
internal fun PathKey.toIpAddress(): IpAddress = if (family == 6) IpAddress.V6(hi, lo) else IpAddress.V4(lo.toInt())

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
