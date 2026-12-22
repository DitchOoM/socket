package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

/** The [PeerKey] of this address: IPv4 as `0xAABBCCDD`, IPv6 as two network-order words, the scope id kept. */
@OptIn(InternalIoApi::class)
internal fun InetSocketAddress.toPeerKey(): PeerKey {
    val ip = address ?: return PeerKey.Unknown

    // java.net.InetAddress hands its bytes out only as a ByteArray.
    @Suppress("NoByteArrayInProd")
    val bytes = ip.address
    return if (ip is Inet4Address) {
        PeerKey.v4(port, bigEndian(bytes, 0, 4))
    } else {
        PeerKey.v6(port, bigEndian(bytes, 0, 8), bigEndian(bytes, 8, 8), scopeOf(ip))
    }
}

/** The interface index of an IPv6 address that has one, else 0. */
private fun scopeOf(ip: InetAddress): Int = if (ip is Inet6Address) ip.scopeId else 0

/** [ReceiveRecords.from] for the JDK's sender [address]: its bits, and no key. */
@OptIn(InternalIoApi::class)
internal fun ReceiveRecords.from(
    index: Int,
    address: InetSocketAddress,
) {
    val ip = address.address

    // java.net.InetAddress hands its bytes out only as a ByteArray.
    @Suppress("NoByteArrayInProd")
    val bytes = ip.address
    if (ip is Inet4Address) {
        from(index, PeerFamily.V4, address.port, 0L, bigEndian(bytes, 0, 4), 0)
    } else {
        from(index, PeerFamily.V6, address.port, bigEndian(bytes, 0, 8), bigEndian(bytes, 8, 8), scopeOf(ip))
    }
}

/** The socket address of this key, or null for [PeerFamily.Unknown], which names no address. */
@OptIn(InternalIoApi::class)
internal fun PeerKey.toInetSocketAddress(): InetSocketAddress? =
    when (family) {
        PeerFamily.Unknown -> null
        // The JDK takes an address only as a ByteArray.
        PeerFamily.V4 -> {
            @Suppress("NoByteArrayInProd")
            val bytes = ByteArray(4)
            putBigEndian(bytes, 0, lo, 4)
            InetSocketAddress(InetAddress.getByAddress(bytes), port)
        }
        PeerFamily.V6 -> {
            @Suppress("NoByteArrayInProd")
            val bytes = ByteArray(16)
            putBigEndian(bytes, 0, hi, 8)
            putBigEndian(bytes, 8, lo, 8)
            InetSocketAddress(Inet6Address.getByAddress(null, bytes, scope), port)
        }
    }

@Suppress("NoByteArrayInProd") // the java.net.InetAddress boundary above
private fun bigEndian(
    bytes: ByteArray,
    from: Int,
    count: Int,
): Long {
    var value = 0L
    for (i in from until from + count) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
    return value
}

@Suppress("NoByteArrayInProd") // the java.net.InetAddress boundary above
private fun putBigEndian(
    bytes: ByteArray,
    at: Int,
    value: Long,
    count: Int,
) {
    for (i in 0 until count) bytes[at + i] = (value ushr (8 * (count - 1 - i))).toByte()
}
