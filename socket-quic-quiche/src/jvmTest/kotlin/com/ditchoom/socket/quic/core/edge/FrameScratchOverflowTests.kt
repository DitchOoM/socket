package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.network
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** An encoder's own refusal is the encoder's, and only a write that does not fit is "too large". */
class FrameScratchOverflowTests {
    private class Refusing(
        private val failure: IllegalArgumentException,
    ) : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            require(value >= 0) { "negative" }
            throw failure
        }

        override fun wireSize(
            value: Int,
            context: EncodeContext,
        ): WireSize = WireSize.Exact(Int.SIZE_BYTES)
    }

    private class Filling(
        private val size: Int,
    ) : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(size) { buffer.writeByte(1) }
        }

        override fun wireSize(
            value: Int,
            context: EncodeContext,
        ): WireSize = WireSize.Exact(size)
    }

    @Test
    fun anEncodersOwnIllegalArgumentPropagatesUnchanged() {
        val scratch = FrameScratch(BufferFactory.network(), BOUND)
        val own = IllegalArgumentException("the encoder's own")
        val thrown = assertFailsWith<IllegalArgumentException> { scratch.encode(Refusing(own), 1, EncodeContext.Empty) }
        assertSame(own, thrown)
        scratch.freeStorage()
    }

    @Test
    fun aValueThatGrowsTheScratchIsDoneAndOneBeyondTheBoundIsTooLarge() {
        val scratch = FrameScratch(BufferFactory.network(), BOUND)
        assertEquals(Encoded.Done, scratch.encode(Filling(BOUND), 1, EncodeContext.Empty))
        assertEquals(Encoded.TooLarge, scratch.encode(Filling(BOUND + 1), 1, EncodeContext.Empty))
        scratch.freeStorage()
    }

    @Test
    fun theBoundHoldsWhenTheFactoryGivesMoreCapacityThanAsked() {
        val scratch = FrameScratch(Roomier(BufferFactory.network()), BOUND)
        assertEquals(Encoded.Done, scratch.encode(Filling(BOUND), 1, EncodeContext.Empty))
        assertEquals(Encoded.TooLarge, scratch.encode(Filling(BOUND + 1), 1, EncodeContext.Empty))
        scratch.freeStorage()
    }

    /** A factory whose buffers are larger than asked for, as an allocator that rounds sizes up gives. */
    private class Roomier(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        override fun allocate(
            size: Int,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.allocate(size + EXTRA, byteOrder)
    }

    private companion object {
        const val BOUND = 4_096
        const val EXTRA = 512
    }
}
