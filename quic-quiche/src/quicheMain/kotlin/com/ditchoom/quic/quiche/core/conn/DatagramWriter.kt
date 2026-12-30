package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** Who can have written what a datagram toward a client says. */
internal enum class DatagramWriter {
    /** Only the other end of the TLS handshake: every packet in it is under keys the handshake made. */
    TheHandshakesPeer,

    /** Whoever saw the client's first datagram: the keys of an Initial packet follow from an id in it (RFC 9001 section 5.2). */
    Anybody,
}

/**
 * Who can have written the first [length] bytes of [datagram], from the headers of its packets alone (RFC 9000 sections 12.2 and 17.2): a
 * packet that is not a version 1 Handshake or 1-RTT one, or headers that do not add up, are [DatagramWriter.Anybody]'s. Reads one byte of a datagram
 * that is a 1-RTT packet.
 */
internal fun writerOf(
    datagram: NativeBytes,
    length: Int,
): DatagramWriter = writerFrom(datagram, 0, length)

private tailrec fun writerFrom(
    datagram: NativeBytes,
    at: Int,
    length: Int,
): DatagramWriter {
    // A short header's packet is the datagram's last: it has no length of its own.
    if (at == length || datagram.byteAt(at) and LONG_FORM == 0) return DatagramWriter.TheHandshakesPeer
    val destination = at + IDS_AT
    if (destination >= length) return DatagramWriter.Anybody
    val source = destination + 1 + datagram.byteAt(destination)
    if (source >= length) return DatagramWriter.Anybody
    val size = source + 1 + datagram.byteAt(source)
    if (size >= length || !isHandshakeV1(datagram, at)) return DatagramWriter.Anybody
    val payload = size + (1 shl (datagram.byteAt(size) ushr VARINT_WIDTH_SHIFT))
    if (payload > length) return DatagramWriter.Anybody
    var bytes = (datagram.byteAt(size) and VARINT_VALUE).toLong()
    // per-byte: a length of at most eight bytes, which may be the datagram's last: a wider read could pass its end
    for (next in size + 1 until payload) bytes = (bytes shl Byte.SIZE_BITS) or datagram.byteAt(next).toLong()
    if (bytes > length - payload) return DatagramWriter.Anybody
    return writerFrom(datagram, payload + bytes.toInt(), length)
}

private fun isHandshakeV1(
    datagram: NativeBytes,
    at: Int,
): Boolean {
    val highBytes = datagram.byteAt(at + 1) or datagram.byteAt(at + 2) or datagram.byteAt(at + 3)
    return highBytes == 0 && datagram.byteAt(at + 4) == QUIC_V1 && (datagram.byteAt(at) ushr TYPE_SHIFT) and TYPE_MASK == HANDSHAKE_TYPE
}

private const val LONG_FORM = 0x80

/** Where a long header's connection ids begin, each behind the byte of its length. */
private const val IDS_AT = 5
private const val TYPE_SHIFT = 4
private const val TYPE_MASK = 3
private const val HANDSHAKE_TYPE = 2

/** The last byte of version 1, whose others are zero. */
private const val QUIC_V1 = 1
private const val VARINT_WIDTH_SHIFT = 6
private const val VARINT_VALUE = 0x3f
