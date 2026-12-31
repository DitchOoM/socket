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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * Two writers of one link on two threads: the flush that the first asked for runs while the second, which saw it on its way, has not put
 * its bytes down yet. A write that answered success leaves all the same.
 */
class AppendBesideAFlushTests {
    /** Holds what it is given; [turn] runs it, as another worker of a pool does. */
    private class Pool : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val queued get() = queue.size

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun turn() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = error("nobody waits")
    }

    private class Link :
        WriteRoute,
        ThrownFailures {
        val sent = ArrayList<Byte>()
        override val clock: Clock = StillClock

        override fun now(bytes: ReadBuffer): Any {
            while (bytes.hasRemaining()) sent += bytes.readByte()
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

    /** One byte a message; [beforeItsBytes] runs once, after the write looked for a flush on its way and before its byte is down. */
    private class OneByte : Codec<Byte> {
        var beforeItsBytes = {}

        override val wireSize: WireSize
            get() {
                val race = beforeItsBytes
                beforeItsBytes = {}
                race()
                return WireSize.exact(1.bytes)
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

    private val link = Link()
    private val codec = OneByte()
    private val first = Pool()
    private val sends = ChunkedSends(link, link, { BufferFactory.managed() }, { SendBudget.Default }, first)

    /** The first writer's message, whose flush waits for a turn of [first]. */
    private fun theFirstWrites() {
        assertEquals<Any>(Unit, sends.appendNow(codec, 1, first))
        assertEquals(1, first.queued, "the first write's flush waits for a worker")
    }

    private fun assertBothLeft() {
        assertEquals(listOf<Byte>(1, 2), link.sent, "no turn of a dispatcher is left to run")
        assertEquals(0L, sends.owedBytes())
    }

    @Test
    fun aFlushAfterBothWritesTakesBoth() {
        theFirstWrites()
        assertEquals<Any>(Unit, sends.appendNow(codec, 2, first))
        assertEquals(1, first.queued, "one flush for both")
        first.turn()
        assertBothLeft()
    }

    @Test
    fun aWriteThatSawAFlushOnItsWayLeavesWhenThatFlushRanBeforeItsBytesWereDown() {
        theFirstWrites()
        codec.beforeItsBytes = first::turn
        assertEquals<Any>(Unit, sends.appendNow(codec, 2, first))
        first.turn()
        assertBothLeft()
    }

    @Test
    fun soDoesTheWriteOfAWriterOnAnotherDispatcherInATurnOfItsOwn() {
        val second = Pool()
        theFirstWrites()
        codec.beforeItsBytes = first::turn
        assertEquals<Any>(Unit, sends.appendNow(codec, 2, second))
        assertEquals(0 to 1, first.queued to second.queued, "its flush is asked of its own dispatcher")
        second.turn()
        assertBothLeft()
    }

    @Test
    fun soDoesTheWriteOfAWriterWhoseDispatcherGivesNoLaterTurn() {
        theFirstWrites()
        codec.beforeItsBytes = first::turn
        assertEquals<Any>(Unit, sends.appendNow(codec, 2, Dispatchers.Unconfined))
        assertEquals(0, first.queued)
        assertBothLeft()
    }
}
