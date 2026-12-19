package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * Encode ALPN protocols directly into a [BufferFactory]-allocated buffer.
 *
 * The RFC 7301 wire format: each name after its length in one byte.
 *
 * Caller must free the returned buffer.
 */
@InternalQuicApi fun encodeAlpnList(
    protocols: List<ApplicationProtocol>,
    factory: BufferFactory,
): PlatformBuffer {
    // 1 byte length prefix + the protocol's UTF-8 octets. The prefix counts OCTETS, not UTF-16 code
    // units; ApplicationProtocol.octets is that count, so the prefix, the allocation, and the bytes
    // writeText emits are the same number on every platform.
    var totalSize = 0
    for (proto in protocols) {
        totalSize += 1 + proto.octets
    }
    val buffer = factory.allocate(totalSize.bytes)
    for (proto in protocols) {
        buffer.writeByte(proto.octets.toByte())
        buffer.writeText(proto.name, Utf8.Lenient)
    }
    buffer.resetForRead()
    return buffer
}

/**
 * QUIC connection-ID max length (RFC 9000 §17.2 — 20 bytes): the most a PEER may choose. Size every
 * buffer that receives a peer-chosen id with this; size nothing this endpoint issues with it — that is
 * [QUIC_ISSUED_CONN_ID_LEN].
 */
@InternalQuicApi const val QUIC_MAX_CONN_ID_LEN = 20

/**
 * Length of every connection ID this endpoint issues — the client's SCID, the server's SCID, and each
 * spare id sent in NEW_CONNECTION_ID. 16 bytes still carries 128 random bits, and saves 4 bytes in
 * every short-header packet the peer sends us.
 *
 * Not the 20-byte maximum because packet analysers follow a migrated path by connection ID, and
 * Wireshark's QUIC dissector links a new 4-tuple to its connection only after a first lookup that
 * assumes a 20-byte DCID has missed. With a 20-byte id that lookup hits, the new path is never
 * linked, and a peer using zero-length ids has its packets on that path left undecryptable — so a
 * capture of a rebind (the interop runner's rebind-port / rebind-addr checks) shows no
 * PATH_CHALLENGE. Ids of any other length from 4 to 19 bytes link correctly.
 */
@InternalQuicApi const val QUIC_ISSUED_CONN_ID_LEN = 16
