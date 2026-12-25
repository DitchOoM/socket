@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.message.asStream
import com.ditchoom.io.message.readEach
import com.ditchoom.io.message.receive
import com.ditchoom.io.message.send
import com.ditchoom.io.read
import com.ditchoom.io.testkit.message.MemoryKind
import com.ditchoom.io.testkit.message.memoryMessagePair
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.io.write
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `MessageChannel.asStream()` copies nothing, proved on the memory fake, whose wire holds one copy of each piece (the borrowed send is
 * copied once there, as any queueing engine does): what a stream read is lent is that same buffer, and what a stream write hands the
 * channel is the caller's own buffer (the same object, with its limit narrowed to the piece).
 */
class MemoryMessageZeroCopyTests {
    @Test
    fun aStreamReadIsLentTheChannelsOwnPieceBuffer() =
        runTest {
            val (left, right) = memoryMessagePair(clock = handClock())
            left.send(MemoryKind.Binary, bufferOf("zero copy")).fold({ }, { throw AssertionError("$it") })
            val stream = right.asStream(MemoryKind.Binary)
            var lentIsPiece = false
            val seen =
                stream
                    .read {
                        lentIsPiece = unguarded() === right.lastDelivered
                        readString()
                    }.fold({ it }, { throw AssertionError("$it") })
            assertEquals("zero copy", seen)
            assertEquals(true, lentIsPiece, "the stream was lent a buffer other than the channel's piece")
        }

    @Test
    fun aMessageReadIsLentTheSameBufferAsTheStreamIs() =
        runTest {
            val (left, right) = memoryMessagePair(clock = handClock())
            left.send(MemoryKind.Binary, bufferOf("same")).fold({ }, { throw AssertionError("$it") })
            var lentIsPiece = false
            right
                .receive {
                    readEach { lentIsPiece = unguarded() === right.lastDelivered }
                }.fold({ }, { throw AssertionError("$it") })
            assertEquals(true, lentIsPiece)
        }

    @Test
    fun aStreamWriteHandsTheChannelTheCallersOwnBuffer() =
        runTest {
            val (left, _) = memoryMessagePair(clock = handClock())
            val stream = left.asStream(MemoryKind.Binary)
            val mine = bufferOf("mine")
            stream.write(mine).fold({ }, { throw AssertionError("$it") })
            assertSame(mine, left.lastBorrowed)
        }

    private fun bufferOf(text: String) =
        BufferFactory.Default.allocate(text.length.bytes).also {
            it.writeText(text)
            it.resetForRead()
        }
}
