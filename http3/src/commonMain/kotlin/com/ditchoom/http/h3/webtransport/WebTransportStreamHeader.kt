package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.http.h3.writeUnmoved
import com.ditchoom.quic.SizedEncoder

// A stream this side opens in a session starts with its header (draft-ietf-webtrans-http3-17 §4.2, §4.3): the stream's
// type or signal, then the session id. It is encoded in front of the stream's first value, in that value's one send.

/** Whether a session stream's sending direction still owes the peer the stream's header. */
@PublishedApi
internal sealed interface HeaderDue {
    /** How a sending direction starts: owing its header, or owing none. */
    sealed interface Initial : HeaderDue

    /** The header, [type] then [sessionId], goes in front of the next value sent. */
    class Owed(
        val type: Long,
        val sessionId: Long,
    ) : Initial {
        /** The header's length on the wire. */
        val bytes: Int = VarIntCodec.encodedLength(type) + VarIntCodec.encodedLength(sessionId)

        fun encode(
            buffer: WriteBuffer,
            context: EncodeContext,
        ) {
            VarIntCodec.encode(buffer, type, context)
            VarIntCodec.encode(buffer, sessionId, context)
        }
    }

    /** A send carrying the header is under way: a call made meanwhile is a second sender. */
    data object Placing : HeaderDue

    /** The header left, or the peer opened the stream and this side owes none. */
    data object Clear : Initial
}

/** [owed]'s header in front of the stream's first value, which [inner] encodes: its size stated as an Int when [inner]'s is. */
@PublishedApi
internal fun <T> headerFirst(
    owed: HeaderDue.Owed,
    inner: Encoder<T>,
): Encoder<T> = if (inner is SizedEncoder<T>) SizedHeaderFirst(owed, inner) else HeaderFirst(owed, inner)

/** [owed]'s header, then [inner]'s encoding of the value: the stream's first value with the header in front. */
internal class HeaderFirst<T>(
    private val owed: HeaderDue.Owed,
    private val inner: Encoder<T>,
) : Encoder<T> {
    override fun encode(
        buffer: WriteBuffer,
        value: T,
        context: EncodeContext,
    ) {
        owed.encode(buffer, context)
        inner.encode(buffer, value, context)
    }

    override fun wireSize(
        value: T,
        context: EncodeContext,
    ): WireSize =
        owed.bytes.bytes.let { header ->
            inner.wireSize(value, context).fold(
                exact = { size -> WireSize.exact(header + size) },
                atLeast = { min, likely -> WireSize.atLeast(header + min, header + likely) },
                atMost = { max, likely -> WireSize.atMost(header + max, header + likely) },
                between = { min, max, likely -> WireSize.between(header + min, header + max, header + likely) },
            )
        }

    override fun sizeHint(
        value: T,
        context: EncodeContext,
    ): Int = owed.bytes + inner.sizeHint(value, context)
}

/** [HeaderFirst] over an [inner] that states its size as an Int, as this does. */
internal class SizedHeaderFirst<T>(
    private val owed: HeaderDue.Owed,
    private val inner: SizedEncoder<T>,
) : SizedEncoder<T> {
    override fun encode(
        buffer: WriteBuffer,
        value: T,
        context: EncodeContext,
    ) {
        owed.encode(buffer, context)
        inner.encode(buffer, value, context)
    }

    override fun encodedBytes(
        value: T,
        context: EncodeContext,
    ): Int = owed.bytes + inner.encodedBytes(value, context)
}

/** The header alone: what finishing a stream that never sent a value sends, with its FIN. */
@PublishedApi
internal object HeaderOnly : SizedEncoder<HeaderDue.Owed> {
    override fun encode(
        buffer: WriteBuffer,
        value: HeaderDue.Owed,
        context: EncodeContext,
    ) = value.encode(buffer, context)

    override fun encodedBytes(
        value: HeaderDue.Owed,
        context: EncodeContext,
    ): Int = value.bytes
}

/** The first [length] of a buffer's remaining bytes, read in place and never moved. */
internal class BytesPiece(
    private val length: Int,
) : SizedEncoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.writeUnmoved(value, value.position(), length)

    override fun encodedBytes(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = length
}
