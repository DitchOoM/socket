package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.PeerKey
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetSocketAddress

/** This socket address as the core's key of a path's end. */
internal fun InetSocketAddress.toPeerKey(): PeerKey {
    val ip = address

    // java.net.InetAddress hands its bytes out only as a ByteArray.
    @Suppress("NoByteArrayInProd")
    val bytes = ip.address
    return if (ip is Inet4Address) {
        PeerKey.v4(port, bigEndian(bytes, 0, 4))
    } else {
        val scope = if (ip is Inet6Address) ip.scopeId else 0
        PeerKey.v6(port, bigEndian(bytes, 0, 8), bigEndian(bytes, 8, 8), scope)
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
