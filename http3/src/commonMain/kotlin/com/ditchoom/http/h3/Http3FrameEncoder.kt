package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.quic.SizedEncoder

/**
 * An HTTP/3 frame (RFC 9114 §7.1) written where the QUIC stream encodes it. Every frame states its exact size, so its
 * Length is written first and nothing is patched back. A payload buffer is read in place and never moved. The bytes are
 * those of the generated `Http3FrameCodec`.
 */
internal object Http3FrameEncoder : SizedEncoder<Http3Frame> {
    override fun encode(
        buffer: WriteBuffer,
        value: Http3Frame,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, value.wireType, context)
        VarIntCodec.encode(buffer, payloadBytes(value).toLong(), context)
        when (value) {
            is Http3Frame.Data -> buffer.writeRemaining(value.payload)
            is Http3Frame.Headers -> buffer.writeRemaining(value.encodedFieldSection)
            is Http3Frame.Settings ->
                for (i in value.entries.indices) {
                    val setting = value.entries[i]
                    VarIntCodec.encode(buffer, setting.identifier, context)
                    VarIntCodec.encode(buffer, setting.value, context)
                }
            is Http3Frame.GoAway -> VarIntCodec.encode(buffer, value.id, context)
            is Http3Frame.MaxPushId -> VarIntCodec.encode(buffer, value.pushId, context)
            is Http3Frame.CancelPush -> VarIntCodec.encode(buffer, value.pushId, context)
            is Http3Frame.PushPromise -> {
                VarIntCodec.encode(buffer, value.pushId, context)
                buffer.writeRemaining(value.encodedFieldSection)
            }
            is Http3Frame.PriorityUpdateRequest -> {
                VarIntCodec.encode(buffer, value.prioritizedElementId, context)
                buffer.writeRemaining(value.priorityFieldValue)
            }
            is Http3Frame.PriorityUpdatePush -> {
                VarIntCodec.encode(buffer, value.prioritizedElementId, context)
                buffer.writeRemaining(value.priorityFieldValue)
            }
            is Http3Frame.Unknown -> buffer.writeRemaining(value.payload)
        }
    }

    override fun encodedBytes(
        value: Http3Frame,
        context: EncodeContext,
    ): Int = frameBytes(value)

    override fun sizeHint(
        value: Http3Frame,
        context: EncodeContext,
    ): Int = frameBytes(value)

    private fun frameBytes(frame: Http3Frame): Int {
        val payload = payloadBytes(frame)
        return VarIntCodec.encodedLength(frame.wireType) + VarIntCodec.encodedLength(payload.toLong()) + payload
    }

    private fun payloadBytes(frame: Http3Frame): Int =
        when (frame) {
            is Http3Frame.Data -> frame.payload.remaining()
            is Http3Frame.Headers -> frame.encodedFieldSection.remaining()
            is Http3Frame.Settings -> {
                var bytes = 0
                for (i in frame.entries.indices) {
                    val setting = frame.entries[i]
                    bytes += VarIntCodec.encodedLength(setting.identifier) + VarIntCodec.encodedLength(setting.value)
                }
                bytes
            }
            is Http3Frame.GoAway -> VarIntCodec.encodedLength(frame.id)
            is Http3Frame.MaxPushId -> VarIntCodec.encodedLength(frame.pushId)
            is Http3Frame.CancelPush -> VarIntCodec.encodedLength(frame.pushId)
            is Http3Frame.PushPromise -> VarIntCodec.encodedLength(frame.pushId) + frame.encodedFieldSection.remaining()
            is Http3Frame.PriorityUpdateRequest ->
                VarIntCodec.encodedLength(frame.prioritizedElementId) + frame.priorityFieldValue.remaining()
            is Http3Frame.PriorityUpdatePush ->
                VarIntCodec.encodedLength(frame.prioritizedElementId) + frame.priorityFieldValue.remaining()
            is Http3Frame.Unknown -> frame.payload.remaining()
        }
}

/**
 * A [SectionToSend] as its HEADERS frame. A send queue encodes a value only into room it has, so a frame encoded to its end is queued: it is
 * in the stream's own queue, which hands it to QUIC later or, when the stream is reset first, never.
 */
internal object SectionFrameEncoder : SizedEncoder<SectionToSend> {
    override fun encode(
        buffer: WriteBuffer,
        value: SectionToSend,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, Http3FrameType.HEADERS, context)
        VarIntCodec.encode(buffer, value.payload.remaining().toLong(), context)
        buffer.writeRemaining(value.payload)
        value.queued()
    }

    override fun encodedBytes(
        value: SectionToSend,
        context: EncodeContext,
    ): Int = frameBytes(value)

    override fun sizeHint(
        value: SectionToSend,
        context: EncodeContext,
    ): Int = frameBytes(value)

    private fun frameBytes(section: SectionToSend): Int {
        val payload = section.payload.remaining()
        return VarIntCodec.encodedLength(Http3FrameType.HEADERS) + VarIntCodec.encodedLength(payload.toLong()) + payload
    }
}

/**
 * One DATA frame of a body: the [length] bytes [offset] past the body's position, read in place and never moved. A body
 * writer keeps one and aims it at each piece in turn, so a body of any size is sent with no frame object and no staging
 * buffer. Its fields are its writer's alone: they must not change while a send that uses it is under way.
 */
internal class Http3DataPiece(
    var offset: Int = 0,
    var length: Int = 0,
) : SizedEncoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, Http3FrameType.DATA, context)
        VarIntCodec.encode(buffer, length.toLong(), context)
        buffer.write(value, value.position() + offset, length)
    }

    override fun encodedBytes(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = frameBytes()

    override fun sizeHint(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = frameBytes()

    // DATA's type is the one-byte 0x00.
    private fun frameBytes(): Int = 1 + VarIntCodec.encodedLength(length.toLong()) + length
}

/** [source]'s remaining bytes at this buffer's position, moving only this buffer: [WriteBuffer.write] of the range. */
private fun WriteBuffer.writeRemaining(source: ReadBuffer) = write(source, source.position(), source.remaining())
