package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3FrameType
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.http3.codec.wireType
import com.ditchoom.socket.quic.RangeWriter
import com.ditchoom.socket.quic.SizedEncoder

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
            is Http3Frame.Data -> buffer.writeUnmoved(value.payload)
            is Http3Frame.Headers -> buffer.writeUnmoved(value.encodedFieldSection)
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
                buffer.writeUnmoved(value.encodedFieldSection)
            }
            is Http3Frame.Unknown -> buffer.writeUnmoved(value.payload)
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
            is Http3Frame.Unknown -> frame.payload.remaining()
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
        buffer.writeUnmoved(value, value.position() + offset, length)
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

/** A push stream's header (RFC 9114 §4.6): the stream type `0x01`, then the push ID this encoder is sent. */
internal object PushStreamHeader : SizedEncoder<Long> {
    override fun encode(
        buffer: WriteBuffer,
        value: Long,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, Http3StreamType.PUSH, context)
        VarIntCodec.encode(buffer, value, context)
    }

    // The push stream type is the one-byte 0x01.
    override fun encodedBytes(
        value: Long,
        context: EncodeContext,
    ): Int = 1 + VarIntCodec.encodedLength(value)
}

/**
 * Writes [length] bytes of [source] from its index [from] at this buffer's position, moving only this buffer: by the
 * writer's own [RangeWriter.writeRange] when it has one, from [source]'s heap array when it has one, by address when both
 * have one, else through a view of [source].
 */
internal fun WriteBuffer.writeUnmoved(
    source: ReadBuffer,
    from: Int,
    length: Int,
) {
    if (length == 0) return
    if (this is RangeWriter) return writeRange(source, from, length)
    val heap = source.managedMemoryAccess
    if (heap != null) {
        writeBytes(heap.backingArray, heap.arrayOffset + from, length)
        return
    }
    val origin = source.nativeMemoryAccess
    val target = nativeMemoryAccess
    val at = position()
    if (origin != null && target != null && UnsafeMemory.isSupported && at.toLong() + length <= target.nativeSize) {
        UnsafeMemory.copyMemory(origin.nativeAddress + from, target.nativeAddress + at, length.toLong())
        position(at + length)
        return
    }
    val view = source.slice()
    view.position(from - source.position())
    view.setLimit(from - source.position() + length)
    write(view)
}

/** Writes all of [source]'s remaining bytes at this buffer's position, moving only this buffer. */
private fun WriteBuffer.writeUnmoved(source: ReadBuffer) = writeUnmoved(source, source.position(), source.remaining())
