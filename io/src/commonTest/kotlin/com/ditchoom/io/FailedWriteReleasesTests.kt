@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The library owns the memory of `write { }`, `write(segments)` and `write(value, encoder)` and gives it back in every case:
 * when the link ended, when the deadline passed, when the caller was cancelled, when the encoder threw. The pool's own count of
 * runs out is where it began once the write is over, and is still one while the link holds the bytes.
 *
 * The order is forced: the route parks inside its write and the test decides when it ends, how, and what the pool says at that
 * moment. Nothing sleeps and no clock is real.
 */
class FailedWriteReleasesTests {
    private class LinkEnded : Exception()

    private class TimedOut : Exception()

    private class EncoderBroke : RuntimeException()

    private val pool =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = 4096.bytes, factory = BufferFactory.Default)

    private fun Outcome<Unit, Failure>.isOk(): Boolean = fold({ true }, { false })

    private fun out(): Long = pool.stats().let { it.poolMisses - it.currentPoolSize }

    /** A route that parks inside its write holding the caller's bytes, until the test ends it. */
    private inner class ParkedRoute : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock = VirtualClock()

        val entered = CompletableDeferred<Unit>()
        private val over = CompletableDeferred<Unit>()

        /** What the pool counted out the moment the route stopped holding the bytes: they must still have been out. */
        var outWhileHeld = -1L

        override fun now(bytes: ReadBuffer): Any = NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = writeGroup(listOf(bytes), deadline)

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            entered.complete(Unit)
            try {
                over.await()
            } finally {
                // The last read the link makes of the bytes: the memory must still be the caller's, unreleased.
                outWhileHeld = out()
            }
        }

        fun end(how: Throwable? = null) {
            if (how == null) over.complete(Unit) else over.completeExceptionally(how)
        }
    }

    private fun TestScope.link(
        route: WriteRoute,
        budget: SendBudget = SendBudget.Default,
    ): ByteOut {
        val failures =
            ThrownFailures {
                when (it) {
                    is LinkEnded -> LinkFailures.peerReset
                    is TimedOut -> LinkFailures.deadline
                    else -> throw it
                }
            }
        val sends = ChunkedSends(route, failures, { pool }, { budget }, StandardTestDispatcher(testScheduler))
        return object : ByteOut {
            override val writePolicy: Deadline = Deadline.UntilClosed
            override val scopedSends: ScopedSends = sends
        }
    }

    private val encoder =
        object : Encoder<Int> {
            override fun wireSize(
                value: Int,
                context: EncodeContext,
            ): WireSize = WireSize.exact(16.bytes)

            override fun encode(
                buffer: WriteBuffer,
                value: Int,
                context: EncodeContext,
            ) {
                repeat(4) { buffer.writeInt(value) }
            }
        }

    private val throwingEncoder =
        object : Encoder<Int> {
            override fun wireSize(
                value: Int,
                context: EncodeContext,
            ): WireSize = WireSize.exact(16.bytes)

            override fun encode(
                buffer: WriteBuffer,
                value: Int,
                context: EncodeContext,
            ): Unit = throw EncoderBroke()
        }

    private suspend fun ByteOut.typed(): Outcome<Unit, Failure> = write(7, encoder)

    private suspend fun ByteOut.built(): Outcome<Unit, Failure> = write { repeat(4) { writeInt(7) } }

    private suspend fun ByteOut.segmented(): Outcome<Unit, Failure> {
        val chain = scopedSends.chain()
        repeat(4) { chain.writeInt(7) }
        return write(byteSegmentsOf(chain.sealHandle()))
    }

    /** The write parks in the route holding its bytes; [how] ends the route's write; the write's memory is back and was not before. */
    private fun TestScope.endsWith(
        verb: suspend ByteOut.() -> Outcome<Unit, Failure>,
        how: Throwable?,
        cancelled: Boolean = false,
    ) {
        val route = ParkedRoute()
        val link = link(route)
        var answer: Outcome<Unit, Failure>? = null
        val job: Job = launch { answer = link.verb() }
        runCurrent()
        assertTrue(route.entered.isCompleted, "the write never reached the route")
        assertEquals(1L, out(), "the link holds the bytes, so their run is out")
        if (cancelled) job.cancel() else route.end(how)
        runCurrent()
        assertEquals(1L, route.outWhileHeld, "the run went back while the link could still read it: ${route.outWhileHeld}")
        assertEquals(0L, out(), "the write is over and its run is still out")
        if (!cancelled) assertFalse(answer!!.isOk(), "the write was told it succeeded")
    }

    @Test
    fun typedWriteGivesItsRunBackWhenTheLinkEnded() = runTest { endsWith({ typed() }, LinkEnded()) }

    @Test
    fun typedWriteGivesItsRunBackWhenTheDeadlinePassedWhileTheLinkHeldTheBytes() = runTest { endsWith({ typed() }, TimedOut()) }

    @Test
    fun typedWriteGivesItsRunBackWhenCancelledWhileParked() = runTest { endsWith({ typed() }, null, cancelled = true) }

    @Test
    fun typedWriteGivesItsRunBackWhenItSucceeds() = runTest { endsWith2Ok { typed() } }

    @Test
    fun builtWriteGivesItsRunBackWhenTheLinkEnded() = runTest { endsWith({ built() }, LinkEnded()) }

    @Test
    fun builtWriteGivesItsRunBackWhenTheDeadlinePassedWhileTheLinkHeldTheBytes() = runTest { endsWith({ built() }, TimedOut()) }

    @Test
    fun builtWriteGivesItsRunBackWhenCancelledWhileParked() = runTest { endsWith({ built() }, null, cancelled = true) }

    @Test
    fun segmentedWriteGivesItsRunBackWhenTheLinkEnded() = runTest { endsWith({ segmented() }, LinkEnded()) }

    @Test
    fun segmentedWriteGivesItsRunBackWhenTheDeadlinePassedWhileTheLinkHeldTheBytes() = runTest { endsWith({ segmented() }, TimedOut()) }

    @Test
    fun segmentedWriteGivesItsRunBackWhenCancelledWhileParked() = runTest { endsWith({ segmented() }, null, cancelled = true) }

    private fun TestScope.endsWith2Ok(verb: suspend ByteOut.() -> Outcome<Unit, Failure>) {
        val route = ParkedRoute()
        val link = link(route)
        var answer: Outcome<Unit, Failure>? = null
        launch { answer = link.verb() }
        runCurrent()
        assertEquals(1L, out())
        route.end()
        runCurrent()
        assertTrue(answer!!.isOk())
        assertEquals(0L, out())
    }

    private fun Outcome<Unit, Failure>.notEncoded(): Throwable? = fold({ null }, { (it as? NotEncoded)?.cause })

    @Test
    fun typedWriteThatCannotBeEncodedIsNotEncodedGivesItsRunBackAndTheLinkGoesOn() =
        runTest {
            val route = ParkedRoute()
            val link = link(route)
            val answer = link.write(7, throwingEncoder)
            assertTrue(answer.notEncoded() is EncoderBroke, "the encoder's own failure is the answer: $answer")
            assertEquals(0L, out())
            assertFalse(route.entered.isCompleted, "nothing was sent")
            // The link is as it was: the next write goes.
            val next = launch { link.write(7, encoder) }
            runCurrent()
            assertTrue(route.entered.isCompleted, "the next write did not reach the link")
            route.end()
            runCurrent()
            assertTrue(next.isCompleted)
            assertEquals(0L, out())
        }

    @Test
    fun builtWriteThatCannotBeBuiltIsNotEncodedGivesItsRunBackAndTheLinkGoesOn() =
        runTest {
            val route = ParkedRoute()
            val link = link(route)
            val answer =
                link.write {
                    writeInt(1)
                    throw EncoderBroke()
                }
            assertTrue(answer.notEncoded() is EncoderBroke, "the builder's own failure is the answer: $answer")
            assertEquals(0L, out())
            assertFalse(route.entered.isCompleted, "nothing was sent")
            val next = launch { link.built() }
            runCurrent()
            assertTrue(route.entered.isCompleted)
            route.end()
            runCurrent()
            assertTrue(next.isCompleted)
        }

    @Test
    fun aCancellationInsideTheEncoderIsStillACancellation() =
        runTest {
            val link = link(ParkedRoute())
            val cancelling =
                object : Encoder<Int> {
                    override fun wireSize(
                        value: Int,
                        context: EncodeContext,
                    ): WireSize = WireSize.exact(16.bytes)

                    override fun encode(
                        buffer: WriteBuffer,
                        value: Int,
                        context: EncodeContext,
                    ): Unit = throw kotlinx.coroutines.CancellationException("cancelled")
                }
            assertFailsWith<kotlinx.coroutines.CancellationException> { link.write(7, cancelling) }
            assertEquals(0L, out())
        }

    // ---- the batched path: queue(value, codec) ----------------------------------------------------------------------

    private class Message(
        val size: Int,
        val throws: Boolean = false,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            if (throws) throw EncoderBroke()
            repeat(size / 4) { buffer.writeInt(value) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    private val budget = SendBudget(highBytes = 4096, lowBytes = 1024, runBytes = 4096)

    /** Closes the link and lets what it still owes finish: the runs it kept go back. */
    private fun TestScope.finish(
        link: ByteOut,
        route: ParkedRoute,
    ) {
        link.scopedSends.closeAfterFlush(Deadline.UntilClosed) { }
        route.end()
        advanceUntilIdle()
    }

    @Test
    fun appendedWriteGivesItsRunBackWhenTheLinkEnded() =
        runTest {
            val route = ParkedRoute()
            val link = link(route, budget)
            launch { link.queue(1, Message(64)) }
            runCurrent()
            assertTrue(route.entered.isCompleted)
            route.end(LinkEnded())
            runCurrent()
            var next: Outcome<Unit, Failure>? = null
            launch { next = link.queue(2, Message(64)) }
            runCurrent()
            assertFalse(next!!.isOk(), "a write after the failed flush is told")
            finish(link, route)
            assertEquals(0L, out())
        }

    @Test
    fun appendedWriteGivesItsRunBackWhenCancelledWhileWaitingForRoom() =
        runTest {
            val route = ParkedRoute()
            val link = link(route, budget)
            launch { link.queue(1, Message(4096)) }
            runCurrent()
            val waiting = launch { link.queue(2, Message(64)) }
            runCurrent()
            waiting.cancel()
            runCurrent()
            finish(link, route)
            assertEquals(0L, out())
        }

    @Test
    fun appendedWriteGivesItsRunBackWhenTheDeadlinePassedWaitingForRoom() =
        runTest {
            val route = ParkedRoute()
            val link = link(route, budget)
            launch { link.queue(1, Message(4096)) }
            runCurrent()
            var late: Outcome<Unit, Failure>? = null
            launch { late = link.queue(2, Message(64), Deadline.Within(50.milliseconds)) }
            runCurrent()
            route.clock.advance(51.milliseconds.inWholeNanoseconds)
            runCurrent()
            assertFalse(late!!.isOk())
            finish(link, route)
            assertEquals(0L, out())
        }

    @Test
    fun appendedWriteThatCannotBeEncodedIsNotEncodedGivesItsRunBackAndTheLinkGoesOn() =
        runTest {
            val route = ParkedRoute()
            val link = link(route, budget)
            assertTrue(link.queue(1, Message(64, throws = true)).notEncoded() is EncoderBroke)
            assertTrue(link.queue(2, Message(64)).isOk(), "the link went on")
            finish(link, route)
            assertEquals(0L, out())
        }
}
