package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.NeverThis
import com.ditchoom.socket.quic.QuicSendSeam
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite

/**
 * A WebTransport stream's sending direction over [peer], for the stream surface's own tests: a value is encoded as the
 * core encodes it, all or none, and refused as too large past [valueMaxBytes]; a try-send answers [trySendRefusal] when
 * set; [afterTaken] runs once a send's bytes were taken, before it answers. Everything else is [FakeSend]'s.
 *
 * Its own class, not [FakeSend]: HTTP/3's allocation gates measure a `QuicSendStream.send` call site that sees
 * [FakeSend], and C2's inlining there depends on that method's shape.
 */
internal class ValueSend(
    id: Long,
    private val peer: ConnectStreamPeer,
) : SeamSendStream() {
    private val fake = FakeSend(id, peer)
    override val id get() = fake.id
    override val writePolicy get() = fake.writePolicy

    override suspend fun write(
        bytes: com.ditchoom.buffer.ReadBuffer,
        end: SendEnd,
        policy: com.ditchoom.buffer.flow.WritePolicy,
    ) = fake.write(bytes, end, policy)

    override suspend fun writeEnd() = fake.writeEnd()

    override fun reset(code: com.ditchoom.socket.quic.QuicAppErrorCode) = fake.reset(code)

    /** What the next try-send answers instead of taking the value. */
    var trySendRefusal: StreamSend.NotSent? = null

    /** The most bytes one value may take, as the core takes at most 1 MiB. */
    var valueMaxBytes = Int.MAX_VALUE

    /** Runs once a send's bytes were taken, before it answers: the window a test races a second call in. */
    var afterTaken: () -> Unit = {}

    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        trySendRefusal?.let { return it }
        val encoded = encoded(value, encoder) ?: return NeverThis.TooLarge(tooLarge(value, encoder), valueMaxBytes)
        peer.written(encoded, fin = end == SendEnd.Finish)
        afterTaken()
        return StreamSend.Sent
    }

    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        val encoded = encoded(value, encoder) ?: return NeverThis.TooLarge(tooLarge(value, encoder), valueMaxBytes)
        peer.written(encoded, fin = end == SendEnd.Finish)
        afterTaken()
        return StreamWrite.Written
    }

    override fun tryWriteEnd(): StreamSend {
        trySendRefusal?.let { return it }
        peer.finished()
        return StreamSend.Sent
    }

    // [value] encoded and flipped, or null past [valueMaxBytes]; an encoder that states its size must write that many.
    private fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): ReadBuffer? {
        // The stated byte count, or -1 when the encoder states none.
        val stated = encoder.wireSize(value, EncodeContext.Empty).fold({ it }, { -1 })
        if (stated > valueMaxBytes) return null
        val room = if (stated >= 0) stated else maxOf(encoder.sizeHint(value, EncodeContext.Empty), 4096)
        val encoded = BufferFactory.Default.allocate(room)
        encoder.encode(encoded, value, EncodeContext.Empty)
        if (stated >= 0) {
            check(encoded.position() == stated) { "stated $stated bytes, wrote ${encoded.position()}" }
        }
        if (encoded.position() > valueMaxBytes) return null
        encoded.resetForRead()
        return encoded
    }

    private fun <T> tooLarge(
        value: T,
        encoder: Encoder<T>,
    ): Int =
        encoder.wireSize(value, EncodeContext.Empty).fold(
            { stated -> stated },
            { valueMaxBytes + 1 },
        )
}
