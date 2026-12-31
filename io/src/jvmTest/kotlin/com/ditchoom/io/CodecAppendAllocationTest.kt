@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * A small message appended to a link's run costs no memory, in either way its flush is asked for: before its bytes were down, or after,
 * because the flush on its way had run without them. `jvmAllocationC1Test` runs the same with C2 off.
 */
class CodecAppendAllocationTest {
    private class OneTask : CoroutineDispatcher() {
        private val nothing = Runnable { }
        private var task: Runnable = nothing

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            task = block
        }

        fun turn() {
            val now = task
            task = nothing
            now.run()
        }
    }

    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = error("nobody waits")
    }

    private class Link :
        WriteRoute,
        ThrownFailures {
        var sent = 0L
        override val clock: Clock = StillClock

        override fun now(bytes: ReadBuffer): Any {
            sent += bytes.remaining()
            return Unit
        }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = error("not asked")

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = error("not asked")

        override fun failure(thrown: Throwable): TransferFailed = throw thrown
    }

    /** One byte a message; where [racing], the flush on its way runs before the byte is down. */
    private inner class OneByte : Codec<Byte> {
        var racing = false
        private val size = WireSize.exact(1.bytes)

        override val wireSize: WireSize
            get() {
                if (racing) lane.turn()
                return size
            }

        override fun encode(
            buffer: WriteBuffer,
            value: Byte,
            context: EncodeContext,
        ) {
            buffer.writeByte(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Byte = error("only written")
    }

    private val lane = OneTask()
    private val link = Link()
    private val codec = OneByte()
    private val sends = ChunkedSends(link, link, { BufferFactory.managed() }, { SendBudget.Default }, lane)

    private fun bytesOf(round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        val before = link.sent
        val bytes = AllocationWindows.smallestOn(Thread.currentThread().id, WINDOWS) { repeat(ROUNDS) { round() } }
        assertEquals(2L * WINDOWS * ROUNDS, link.sent - before, "every message left")
        return bytes
    }

    private fun append() = check(sends.appendNow(codec, 7, lane) === Unit)

    @Test
    fun twoAppendsAndTheirFlush() =
        assertEquals(
            0L,
            bytesOf {
                append()
                append()
                lane.turn()
            },
        )

    @Test
    fun anAppendWhoseFlushRanBeforeItsBytesWereDown() {
        val bytes =
            bytesOf {
                append()
                codec.racing = true
                append()
                codec.racing = false
                lane.turn()
            }
        assertEquals(0L, bytes)
    }

    private companion object {
        const val WARM_UP = 50_000
        const val WINDOWS = 10
        const val ROUNDS = 1_000
    }
}
