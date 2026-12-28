package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.udp.EncodedSockAddr
import java.net.InetSocketAddress

/**
 * This JDK address as a C `sockaddr` in native memory from [bufferFactory]: its [PeerKey], written by the one sockaddr
 * encoder (udp's `SockAddrWire`) in this host's layout. The caller frees it.
 */
internal fun InetSocketAddress.toNativeSockAddr(bufferFactory: BufferFactory): EncodedSockAddr = toPeerKey().encodeToNative(bufferFactory)

/**
 * Reconstruct an [InetSocketAddress] from a [PeerKey] decoded via
 * [QuicheApi.decodePeerKey]. Inverse of [toNativeSockAddr] + decode: the key's
 * `lo`/`hi` hold the address bytes in canonical network order interpreted
 * big-endian (see the JNI/FFM/cinterop decode), so the high byte is emitted
 * first. Used by the server egress path to turn `sendInfo.to` into a NIO send
 * destination. Returns null for the empty/unknown family (PeerKey family 0).
 */
internal fun PeerKey.toInetSocketAddress(): InetSocketAddress? {
    val bytes =
        when (family) {
            // java.net.InetAddress requires a ByteArray at this boundary; the 4/16-byte
            // address is tiny and built once per distinct destination (cached upstream).
            PeerFamily.V4 ->
                @Suppress("NoByteArrayInProd") // java.net.InetAddress.getByAddress boundary
                byteArrayOf(
                    (lo ushr 24).toByte(),
                    (lo ushr 16).toByte(),
                    (lo ushr 8).toByte(),
                    lo.toByte(),
                )
            PeerFamily.V6 ->
                @Suppress("NoByteArrayInProd") // java.net.InetAddress.getByAddress boundary
                ByteArray(16).also { b ->
                    for (i in 0 until 8) {
                        b[i] = (hi ushr (8 * (7 - i))).toByte()
                        b[i + 8] = (lo ushr (8 * (7 - i))).toByte()
                    }
                }
            else -> return null
        }
    val address = java.net.InetAddress.getByAddress(bytes)
    return InetSocketAddress(if (scope == 0) address else java.net.Inet6Address.getByAddress(null, bytes, scope), port)
}
