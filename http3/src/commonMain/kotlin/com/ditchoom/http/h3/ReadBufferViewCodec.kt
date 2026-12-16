package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.unwrapFully

/**
 * Opaque-payload codec for [Http3Frame]'s `@RemainingBytes` [ReadBuffer]
 * fields (DATA bodies, HEADERS / PUSH_PROMISE field sections).
 *
 * A [ViewCodec]: decode yields a zero-copy **view** over the frame-bounded
 * region (a slice of the storage), whose lifetime is tied to the buffer the
 * frame was decoded from — the same borrow contract [Http3StreamReader]
 * documents ("read or copy the payload before the next `nextFrame` call").
 * Encode is **non-destructive**: the payload's position is restored after
 * copying, so a frame can be size-checked and re-encoded without its payload
 * draining (matching the previous hand-written codec).
 */
internal object ReadBufferViewCodec : ViewCodec<ReadBuffer> {
    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer {
        // A slice of the storage itself, as the lent view's own: a pool's slice holds its run out of the pool until someone frees
        // it, and no one frees a decoded frame's payload (it is valid until the buffer it came from is given back).
        val at = buffer.position()
        val size = buffer.remaining()
        val view = buffer.unwrapFully().slice(at, size)
        buffer.position(at + size)
        return view
    }

    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        val savedPosition = value.position()
        buffer.write(value)
        value.position(savedPosition)
    }

    override val wireSize: WireSize = WireSize.atLeast(0.bytes)

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.remaining().bytes)
}
