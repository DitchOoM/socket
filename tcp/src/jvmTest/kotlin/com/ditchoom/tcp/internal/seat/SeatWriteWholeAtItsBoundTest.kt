@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Ops
import com.ditchoom.tcp.internal.seat.tape.TapeChunks
import com.ditchoom.tcp.internal.seat.tape.TapeDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import java.nio.channels.SocketChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A bounded write on the seat whose deadline falls due with a part of it out, all or none: one thread runs the loop's work and the caller, in the test's order. */
class SeatWriteWholeAtItsBoundTest {
    private val dummy = SocketChannel.open().also { it.configureBlocking(false) }
    private val caller = TapeDispatcher()
    private val loop = ChannelLoop("whole at its bound")

    @AfterTest
    fun close() = dummy.close()

    /** A socket that takes what the next of [takes] says, then nothing. */
    private class Metered(
        inner: NioSeatChannel,
        private val takes: ArrayDeque<Int>,
    ) : SeatChannel by inner {
        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            val now = minOf(takes.removeFirstOrNull() ?: 0, sources[0]!!.remaining())
            sources[0]!!.position(sources[0]!!.position() + now)
            return now.toLong()
        }
    }

    private fun abcd() =
        BufferFactory.Default.allocate(4.bytes).also {
            it.writeInt(1)
            it.resetForRead()
        }

    private fun settle() {
        while (caller.runAll() + loop.port.runWork() > 0) Unit
    }

    private fun writeWhoseDeadlineFires(
        vararg takes: Int,
        beforeItsCallerHears: (TcpSeat) -> Unit,
    ): Result<Int> {
        val seat = TcpSeat(Metered(NioSeatChannel(dummy), ArrayDeque(takes.toList())), loop, TapeChunks())
        val write = CoroutineScope(caller).async { runCatching { seat.writeWithin(abcd(), 5.seconds) } }
        settle()
        loop.port.fireDue(Nanos(loop.now().value + 6.seconds.inWholeNanoseconds))
        beforeItsCallerHears(seat)
        settle()
        return write.getCompleted()
    }

    @Test
    fun aWriteWhoseLastByteLeavesAsItsDeadlineFiresIsDone() {
        val said = writeWhoseDeadlineFires(3, 1) { it.ready(Ops.WRITE) }
        assertEquals(4, said.getOrThrow(), "all of it is on the wire: a timeout has the caller send it again")
    }

    @Test
    fun aWriteWithAPartOutSaysHowMuch() {
        val said = writeWhoseDeadlineFires(3) { }
        assertEquals(3L, assertIs<WriteDeadlineExpired>(said.exceptionOrNull()).left)
    }

    @Test
    fun aWriteWithNothingOutSaysSo() {
        val said = writeWhoseDeadlineFires { }
        assertEquals(0L, assertIs<WriteDeadlineExpired>(said.exceptionOrNull()).left)
    }
}
