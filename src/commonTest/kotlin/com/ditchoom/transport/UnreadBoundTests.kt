package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LimitOutOfRange
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** `TransportConfig.maxFrameBytes`: what a link keeps unread and what its `receive` takes, 4 MiB unless set. */
@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)
internal class UnreadBoundTests {
    private val mib = 1 shl 20

    /** A frame of [size] payload bytes behind four length bytes; decoded to [size]. */
    private object SizedCodec : Codec<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun wireSize(
            value: Int,
            context: EncodeContext,
        ): WireSize = WireSize.exact(4 + value)

        override fun peekFrameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): PeekResult =
            if (stream.available() < baseOffset + 4) {
                PeekResult.NeedsMoreData
            } else {
                PeekResult.Complete(4 + stream.peekInt(baseOffset))
            }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private class Linked(
        val memory: MemoryLink,
    ) : ByteIn {
        override val readPolicy: ReadPolicy = ReadPolicy.UntilClosed
        override val maxFrameBytes: Int get() = memory.maxFrameBytes
        override val scopedReads: ScopedReads get() = memory.scopedReads
    }

    /** A link set to [bound] whose peer sends one frame of [size] payload bytes, in 256 KiB chunks. */
    private fun linkWithFrame(
        bound: Int,
        size: Int,
    ): Linked {
        val memory = MemoryLink(bound)
        val wire = BufferFactory.Default.allocate(4 + size)
        wire.writeInt(size)
        repeat(size) { wire.writeByte(0) }
        wire.resetForRead()
        while (wire.hasRemaining()) {
            val part = minOf(CHUNK, wire.remaining())
            val chunk = BufferFactory.Default.allocate(part)
            chunk.write(wire.readBytes(part))
            chunk.resetForRead()
            memory.enqueue(chunk)
        }
        return Linked(memory)
    }

    private fun Outcome<*>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    @Test
    fun theDefaultIsFourMiB() {
        assertEquals(4 * mib, TransportConfig.Default.maxFrameBytes)
        assertEquals(DEFAULT_MAX_FRAME_BYTES, TransportConfig.Default.maxFrameBytes)
        assertEquals(8 * mib, TransportConfig.Default.withMaxFrameBytes(8 * mib).maxFrameBytes)
        assertEquals(TransportConfig.Default.heldBytes, TransportConfig.Default.withMaxFrameBytes(8 * mib).heldBytes)
        assertFailsWith<LimitOutOfRange> { TransportConfig.Default.withMaxFrameBytes(0) }
    }

    @Test
    fun aFrameOfSixMiBIsReceivedOverALinkSetToEight() =
        runTest {
            val link = linkWithFrame(8 * mib, 6 * mib)
            assertEquals(8 * mib, link.maxFrameBytes)
            assertEquals(6 * mib, link.receive(SizedCodec) { size: Int -> size }.fold({ it }, { error("failed: $it") }))
        }

    @Test
    fun aFrameOfSixMiBOverTheDefaultLinkIsRefusedAtFourMiB() =
        runTest {
            val link = linkWithFrame(DEFAULT_MAX_FRAME_BYTES, 6 * mib)
            val end = assertIs<End.Overrun>(link.receive(SizedCodec) { size: Int -> size }.failure())
            assertEquals(Limit.MessageBytes, end.which)
            assertEquals(DEFAULT_MAX_FRAME_BYTES.toLong(), end.bound)
        }

    @Test
    fun aFrameOverTheSetBoundAnswersOverrunWithThatBound() =
        runTest {
            val link = linkWithFrame(2 * mib, 3 * mib)
            val end = assertIs<End.Overrun>(link.receive(SizedCodec) { size: Int -> size }.failure())
            assertEquals(Limit.MessageBytes, end.which)
            assertEquals(2L * mib, end.bound)
        }

    @Test
    fun bytesNobodyUsesAreHeldToTheSetBound() =
        runTest {
            val link = linkWithFrame(2 * mib, 3 * mib)
            val end = assertIs<End.Overrun>(link.readEach { })
            assertEquals(Limit.HeldBytes, end.which)
            assertEquals(2L * mib, end.bound)
        }

    private companion object {
        const val CHUNK = 256 * 1024
    }
}
