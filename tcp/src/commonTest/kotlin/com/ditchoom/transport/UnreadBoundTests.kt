package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.tcp.MemoryLink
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
    private object SizedCodec : Codec<Int>, FrameDetector {
        override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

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
        ): WireSize = WireSize.exact((4 + value).bytes)

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            if (stream.available() < baseOffset + 4) {
                FrameSize.NeedsMoreData
            } else {
                FrameSize.declared(0, (4 + stream.peekInt(baseOffset)).toLong())
            }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private class Linked(
        val memory: MemoryLink,
    ) : ByteIn {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val maxFrameBytes: ByteCount get() = memory.maxFrameBytes
        override val scopedReads: ScopedReads get() = memory.scopedReads
    }

    /** A link set to [bound] whose peer sends one frame of [size] payload bytes, in 256 KiB chunks. */
    private fun linkWithFrame(
        bound: ByteCount,
        size: Int,
    ): Linked {
        val memory = MemoryLink(bound)
        val wire = BufferFactory.Default.allocate((4 + size).bytes)
        wire.writeInt(size)
        repeat(size) { wire.writeByte(0) }
        wire.resetForRead()
        while (wire.hasRemaining()) {
            val part = minOf(CHUNK, wire.remaining())
            val chunk = BufferFactory.Default.allocate(part.bytes)
            chunk.write(wire.readBytes(part))
            chunk.resetForRead()
            memory.enqueue(chunk) // copies: the chunk is this fixture's, and goes back
            chunk.freeIfNeeded()
        }
        wire.freeIfNeeded()
        return Linked(memory)
    }

    private fun Outcome<*, *>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    @Test
    fun theDefaultIsFourMiB() {
        assertEquals((4 * mib).bytes, TransportConfig.Default.maxFrameBytes)
        assertEquals(DEFAULT_MAX_FRAME_BYTES, TransportConfig.Default.maxFrameBytes)
        assertEquals((8 * mib).bytes, TransportConfig.Default.withMaxFrameBytes((8 * mib).bytes).maxFrameBytes)
        assertEquals(TransportConfig.Default.heldBytes, TransportConfig.Default.withMaxFrameBytes((8 * mib).bytes).heldBytes)
        assertFailsWith<LimitOutOfRange> { TransportConfig.Default.withMaxFrameBytes(0.bytes) }
    }

    @Test
    fun aFrameOfSixMiBIsReceivedOverALinkSetToEight() =
        runTest {
            val link = linkWithFrame((8 * mib).bytes, 6 * mib)
            assertEquals((8 * mib).bytes, link.maxFrameBytes)
            assertEquals(6 * mib, link.read(SizedCodec) { size: Int -> size }.fold({ it }, { error("failed: $it") }))
        }

    @Test
    fun aFrameOfSixMiBOverTheDefaultLinkIsRefusedAtFourMiB() =
        runTest {
            val link = linkWithFrame(DEFAULT_MAX_FRAME_BYTES, 6 * mib)
            val end = assertIs<End.Overrun>(link.read(SizedCodec) { size: Int -> size }.failure())
            assertEquals(Limit.MessageBytes, end.which)
            assertEquals(DEFAULT_MAX_FRAME_BYTES.inWholeBytes, end.bound)
        }

    @Test
    fun aFrameOverTheSetBoundAnswersOverrunWithThatBound() =
        runTest {
            val link = linkWithFrame((2 * mib).bytes, 3 * mib)
            val end = assertIs<End.Overrun>(link.read(SizedCodec) { size: Int -> size }.failure())
            assertEquals(Limit.MessageBytes, end.which)
            assertEquals(2L * mib, end.bound)
        }

    @Test
    fun bytesNobodyUsesAreHeldToTheSetBound() =
        runTest {
            val link = linkWithFrame((2 * mib).bytes, 3 * mib)
            val end = assertIs<End.Overrun>(link.readEach { })
            assertEquals(Limit.HeldBytes, end.which)
            assertEquals(2L * mib, end.bound)
        }

    private companion object {
        const val CHUNK = 256 * 1024
    }
}
