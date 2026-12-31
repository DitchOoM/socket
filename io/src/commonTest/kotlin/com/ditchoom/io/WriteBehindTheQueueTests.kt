@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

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
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * What an answer promises: `queue` that the message is in the link's queue, `write` in every form that the link took the message and all that
 * was queued before it, `flush` that the link took what was queued.
 */
class WriteBehindTheQueueTests {
    /** One byte, its value. */
    private object OneByte : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(1.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeByte(value.toByte())
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = error("only written")
    }

    /** What the link under the queue does with the next write. */
    private sealed interface Next {
        data object Takes : Next

        /** The write waits until [gate] is done. */
        class Holds(
            val gate: CompletableDeferred<Unit>,
        ) : Next

        class Fails(
            val why: TransferFailed,
        ) : Next
    }

    private class Broken(
        val why: TransferFailed,
    ) : Exception()

    /** A link that takes a write at once, or has it wait or fail as [next] says. */
    private class Link :
        WriteRoute,
        ThrownFailures {
        override val clock: Clock = VirtualClock()
        var next: Next = Next.Takes
        val took = mutableListOf<Int>()

        override fun now(bytes: ReadBuffer): Any = nowGroup(listOf(bytes))

        override fun atOnce(bytes: ReadBuffer): Any = nowGroup(listOf(bytes))

        override fun nowGroup(buffers: List<ReadBuffer>): Any = if (next === Next.Takes) take(buffers) else NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = writeGroup(listOf(bytes), deadline)

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            when (val now = next) {
                Next.Takes -> Unit
                is Next.Holds -> now.gate.await()
                is Next.Fails -> throw Broken(now.why)
            }
            take(buffers)
        }

        private fun take(buffers: List<ReadBuffer>) {
            for (buffer in buffers) while (buffer.hasRemaining()) took.add(buffer.readByte().toInt())
        }

        override fun failure(thrown: Throwable): TransferFailed = if (thrown is Broken) thrown.why else throw thrown
    }

    private fun TestScope.over(link: Link): ByteOut {
        val sends =
            ChunkedSends(link, link, { BufferFactory.managed() }, { SendBudget.Default }, StandardTestDispatcher(testScheduler))
        return object : ByteOut {
            override val writePolicy: Deadline = Deadline.UntilClosed
            override val scopedSends: ScopedSends = sends
        }
    }

    private val reset = End.PeerReset(EndCode.None)

    private fun Outcome<Unit, Failure>.why(): Any = fold({ "ok" }, { it })

    /** The forms of a write of the one byte 9, by name. */
    private val forms: List<Pair<String, suspend (ByteOut) -> Outcome<Unit, Failure>>> =
        listOf(
            "a value" to { it.write(9, OneByte) },
            "a block" to { it.write { writeByte(9) } },
            "a buffer" to {
                val bytes = BufferFactory.managed().allocate(1.bytes)
                bytes.writeByte(9)
                bytes.resetForRead()
                it.write(bytes)
            },
            "a buffer within a bound" to {
                val bytes = BufferFactory.managed().allocate(1.bytes)
                bytes.writeByte(9)
                bytes.resetForRead()
                it.write(bytes, Deadline.Within(1.minutes))
            },
        )

    @Test
    fun aWriteOnALinkThePeerResetAnswersTheReset() =
        runTest {
            for ((form, write) in forms) {
                val link = Link()
                link.next = Next.Fails(reset)
                assertEquals<Any>(reset, write(over(link)).why(), form)
            }
        }

    @Test
    fun aQueuedMessageIsAnsweredBeforeTheResetAndTheFlushAnswersTheReset() =
        runTest {
            val link = Link()
            link.next = Next.Fails(reset)
            val out = over(link)
            assertEquals<Any>("ok", out.queue(1, OneByte).why())
            assertEquals<Any>(reset, out.flush().why())
            assertEquals<Any>(reset, out.queue(2, OneByte).why(), "the next one says it too")
        }

    @Test
    fun aWriteAnswersOnceTheLinkHasItAndAllThatWasQueuedBeforeIt() =
        runTest {
            for ((form, write) in forms) {
                val link = Link()
                val gate = CompletableDeferred<Unit>()
                link.next = Next.Holds(gate)
                val out = over(link)
                assertTrue(out.queue(1, OneByte).fold({ true }, { false }))
                assertTrue(out.queue(2, OneByte).fold({ true }, { false }))
                val written = async { write(out).also { link.took.add(-1) } }
                runCurrent()
                assertFalse(written.isCompleted, "$form: the link has none of it")
                gate.complete(Unit)
                assertEquals<Any>("ok", written.await().why())
                assertEquals(listOf(1, 2, 9, -1), link.took, form)
            }
        }

    /** The bound of the queue's own write passed with nothing of it out: the link goes on, and the queued message is lost. */
    @Test
    fun aWriteBehindALostMessageAnswersTheLossAndIsNotSent() =
        runTest {
            for ((form, write) in forms) {
                val link = Link()
                link.next = Next.Fails(DeadlinePassed(0))
                val out = over(link)
                assertTrue(out.queue(1, OneByte).fold({ true }, { false }))
                runCurrent()
                link.next = Next.Takes
                assertIs<DeadlinePassed>(write(out).why(), form)
                assertEquals(emptyList(), link.took, "$form: it would look as if nothing were missing in front of it")
            }
        }

    @Test
    fun aWriteOfNothingStillAnswersForWhatWasQueued() =
        runTest {
            val nothing = BufferFactory.managed().allocate(1.bytes).apply { resetForRead() }
            for ((form, write) in listOf<Pair<String, suspend (ByteOut) -> Outcome<Unit, Failure>>>(
                "a buffer" to { it.write(nothing) },
                "a block" to { it.write { } },
            )) {
                val link = Link()
                link.next = Next.Fails(reset)
                val out = over(link)
                assertTrue(out.queue(1, OneByte).fold({ true }, { false }))
                assertEquals<Any>(reset, write(out).why(), form)
            }
        }

    @Test
    fun aFlushSendsNothingTwiceAndAnswersOkWithNothingQueued() =
        runTest {
            val link = Link()
            val out = over(link)
            assertEquals<Any>("ok", out.flush().why())
            out.queue(1, OneByte).fold({ }, { error("$it") })
            assertEquals<Any>("ok", out.flush().why())
            assertEquals(listOf(1), link.took)
            assertEquals<Any>("ok", out.flush().why())
            runCurrent()
            assertEquals(listOf(1), link.took)
        }

    /** Nobody flushes: the message leaves once the sender's dispatcher ran what it held. */
    @Test
    fun aQueuedMessageLeavesWithoutAFlush() =
        runTest {
            val link = Link()
            val out = over(link)
            out.queue(1, OneByte).fold({ }, { error("$it") })
            assertEquals(emptyList(), link.took)
            runCurrent()
            assertEquals(listOf(1), link.took)
        }
}
