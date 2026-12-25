package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetSocketAddress

/** This socket address as the core's key of a path's end. */
internal fun InetSocketAddress.toPathKey(): PathKey {
    val ip = address

    // java.net.InetAddress hands its bytes out only as a ByteArray.
    @Suppress("NoByteArrayInProd")
    val bytes = ip.address
    return if (ip is Inet4Address) {
        PathKey(family = 4, port = port, hi = 0L, lo = bigEndian(bytes, 0, 4))
    } else {
        val scope = if (ip is Inet6Address) ip.scopeId else 0
        PathKey(family = 6, port = port, hi = bigEndian(bytes, 0, 8), lo = bigEndian(bytes, 8, 8), scope = scope)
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
