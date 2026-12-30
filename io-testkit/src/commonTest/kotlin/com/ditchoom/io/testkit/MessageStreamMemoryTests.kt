@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.ResettableBidiStream
import com.ditchoom.io.message.asStream
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.testkit.message.MemoryKind
import com.ditchoom.io.testkit.message.MemoryMessageChannel
import com.ditchoom.io.testkit.message.memoryMessagePair
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What `MessageChannel.asStream` keeps for its writes comes from the channel's memory, and goes back when the sending direction is over. */
class MessageStreamMemoryTests {
    /** Counts what is taken and what is out; for tests of one thread. */
    private class CountsOut : BufferFactory by BufferFactory.Default {
        var taken = 0
        var out = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            taken++
            out++
            return Counted(BufferFactory.Default.allocate(size, byteOrder))
        }

        private inner class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            BufferWrapper {
            private var given = false

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                check(!given) { "given back twice" }
                given = true
                out--
                inner.freeNativeMemory()
            }
        }
    }

    private object Number : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private enum class Write { Value, Block }

    private suspend fun ResettableBidiStream<MemoryStreamCode>.write(how: Write) =
        when (how) {
            Write.Value -> queue(7, Number)
            Write.Block -> write { writeInt(7) }
        }

    private class Ends(
        val left: MemoryMessageChannel,
        val right: MemoryMessageChannel,
        val stream: ResettableBidiStream<MemoryStreamCode>,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun ended(end: suspend TestScope.(Ends) -> Unit) =
        runTest {
            for (how in Write.entries) {
                for (sent in listOf(true, false)) {
                    val memory = CountsOut()
                    val limit = (MessageLimit.of(16.bytes) as MessageLimit.Made.Limit).limit
                    val (left, right) = memoryMessagePair(leftReceives = limit, memory = memory, clock = handClock())
                    val stream = left.asStream(MemoryKind.Binary)
                    stream.write(how).fold({ }, { error("$it") })
                    if (sent) runCurrent()
                    end(Ends(left, right, stream))
                    runCurrent()
                    val what = "$how, sent before the end: $sent"
                    assertTrue(memory.taken > 0, "$what: nothing came from the channel's memory")
                    assertEquals(0, memory.out, "$what: buffers kept")
                }
            }
        }

    @Test
    fun aFinishedStreamKeepsNothing() = ended { it.stream.closeWrite().fold({ }, { why -> error("$why") }) }

    @Test
    fun aResetStreamKeepsNothing() = ended { it.stream.reset(MemoryStreamCode(3L)) }

    @Test
    fun aChannelFinishedOnItselfKeepsNothing() = ended { it.left.closeWrite().fold({ }, { why -> error("$why") }) }

    @Test
    fun aChannelResetOnItselfKeepsNothing() = ended { it.left.reset(MemoryStreamCode(3L)) }

    /** Nobody reads or writes when the peer resets: the channel's end alone gives the memory back. */
    @Test
    fun aChannelThePeerResetKeepsNothing() = ended { it.right.reset(MemoryStreamCode(3L)) }

    @Test
    fun aChannelEndedByAPeerPastOurLimitKeepsNothing() =
        ended {
            val big = BufferFactory.managed().allocate(17.bytes)
            repeat(17) { big.writeByte(1) }
            big.resetForRead()
            it.right.sendPastTheLimit(big)
            it.stream.read { skip() }.fold({ }, { })
        }

    @Test
    fun aWriteAfterTheEndKeepsNothing() =
        ended {
            it.stream.closeWrite().fold({ }, { why -> error("$why") })
            for (how in Write.entries) it.stream.write(how).fold({ }, { why -> assertSame(End.WeFinished, why) })
        }

    /** A second view made after the end is over from its start. */
    @Test
    fun aViewMadeAfterTheEndKeepsNothing() =
        ended {
            it.left.reset(MemoryStreamCode(3L))
            val late = it.left.asStream(MemoryKind.Binary)
            for (how in Write.entries) late.write(how).fold({ }, { })
        }
}
