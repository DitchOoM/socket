package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.DatagramSend

/**
 * Encodes [value] as one datagram of at most [max] bytes and hands its bytes to [send]. A size [encoder] states over
 * [max] is [DatagramSend.NotSent.TooLarge] before anything is encoded; otherwise the encoder writes through a
 * [PastEndWriter] into memory of [factory]'s, and a count over [max] is [DatagramSend.NotSent.TooLarge]. That memory is
 * freed on every way out; what [encoder] throws leaves unchanged.
 */
internal inline fun <T> encodedDatagram(
    value: T,
    encoder: Encoder<T>,
    max: Int,
    factory: BufferFactory,
    send: (ReadBuffer) -> DatagramSend,
): DatagramSend {
    val context = EncodeContext.Empty
    when (val wire = encoder.wireSize(value, context)) {
        is WireSize.Exact -> if (wire.bytes > max) return DatagramSend.NotSent.TooLarge(max, wire.bytes)
        is WireSize.BackPatch -> Unit
    }
    val scratch = factory.allocate(maxOf(max, 1))
    try {
        scratch.resetForWrite()
        val writer = PastEndWriter(scratch, max)
        encoder.encode(writer, value, context)
        val needed = writer.needed()
        if (needed > max) return DatagramSend.NotSent.TooLarge(max, needed)
        writer.flip()
        return send(scratch)
    } finally {
        scratch.freeIfNeeded()
    }
}
