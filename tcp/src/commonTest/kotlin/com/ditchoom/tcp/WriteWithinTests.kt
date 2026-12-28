@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.GatherStart
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.chunk.WriteTally
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.isClosedFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun bytes(text: String): ReadBuffer =
    BufferFactory.managed().allocate(text.length.bytes).also { b ->
        text.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
    }

/** A sink that takes a gather as the link's inline send does (or fails it), or holds it until the test completes it. */
private class Sink(
    var mode: Mode,
) : GatherSink {
    enum class Mode { Takes, Fails, Holds, TakesPartThenHolds }

    lateinit var writer: PackingWriter

    /** When a caller that found the link free writes: a turn later, the link takes nothing at once. */
    override var start = GatherStart.Now
    private var heldBytes = 0L
    var gathers = 0

    /** Completed when the link holds a gather: the write is then in the link, whatever the clock does next. */
    val held = kotlinx.coroutines.CompletableDeferred<Unit>()

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        gathers++
        var total = 0L
        var w = first
        for (i in 0 until count) {
            total += w.unsent
            if (i + 1 < count) w = w.nextInBatch!!
        }
        when (mode) {
            Mode.Takes -> if (writer.advance(total)) gather(writer.stagedFirst, writer.stagedCount)
            Mode.Fails -> writer.gatherFailed(TransportException(ClosedFault.Closed))
            Mode.TakesPartThenHolds -> {
                // The link takes one byte, as a socket that took part of a write does, and then holds the rest.
                mode = Mode.Holds
                if (writer.advance(1)) gather(writer.stagedFirst, writer.stagedCount)
            }
            Mode.Holds -> {
                heldBytes = total
                writer.gatherCopied()
                held.complete(Unit)
            }
        }
    }

    fun finishHeld() = writer.gatherDone(heldBytes)

    override fun takenCancelled() = Unit
}

/** A clock whose timers ring when the test says so, in the test's own call. */
private class Bell(
    private val clock: HandClock = HandClock(),
) : Clock by clock {
    private val set = mutableListOf<LaneWake>()

    override fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot {
        set += wake
        return OneShot { set -= wake }
    }

    fun ring() = set.toList().forEach { it.wake() }
}

class WriteWithinTests {
    private val sink = Sink(Sink.Mode.Takes)
    private val writer = PackingWriter(sink) { c, r -> c.resumeWith(r) }.also { sink.writer = it }

    @Test
    fun aLinkThatTakesTheBytesAtOnceAnswersWithoutSuspendingUnderAFiniteDeadline() =
        runTest {
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("abcd"), 5.seconds, HandClock()) }
            assertTrue(write.isCompleted, "a write the link took at once suspended")
            assertEquals(4, write.await())
        }

    @Test
    fun anEmptyBufferWritesNothing() =
        runTest {
            assertEquals(0, writer.writeWithin(bytes(""), 5.seconds, HandClock()))
            assertEquals(0, sink.gathers)
        }

    @Test
    fun aGatherThatFailsIsTheWritesFailure() =
        runTest {
            sink.mode = Sink.Mode.Fails
            val write =
                async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.writeWithin(bytes("abcd"), 5.seconds, HandClock()) } }
            assertTrue(write.await().exceptionOrNull().isClosedFailure())
        }

    @Test
    fun aWriteTheLinkHoldsWaitsAndEndsWhenTheLinkTakesIt() =
        runTest {
            sink.mode = Sink.Mode.Holds
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("abcd"), 5.seconds, HandClock()) }
            assertFalse(write.isCompleted)
            sink.finishHeld()
            assertEquals(4, write.await())
        }

    @Test
    fun aWriteTheLinkHoldsPastItsDeadlineAnswersExpired() =
        runTest {
            sink.mode = Sink.Mode.Holds
            val clock = HandClock()
            val write = async { writer.writeWithin(bytes("abcd"), 50.milliseconds, clock) }
            // Armed on the clock: the deadline passes when the test says, not when time has gone by.
            assertEquals(Nanos(50_000_000), clock.sleeps.receive())
            sink.held.await()
            clock.advance(50.milliseconds)
            assertEquals(WRITE_EXPIRED, write.await())
        }

    @Test
    fun aWriteBehindOneInFlightWaitsOnTheQueueAndExpires() =
        runTest {
            sink.mode = Sink.Mode.Holds
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("ab"), Duration.INFINITE, HandClock()) }
            yield()
            val clock = HandClock()
            val second = async { writer.writeWithin(bytes("cd"), 50.milliseconds, clock) }
            assertEquals(Nanos(50_000_000), clock.sleeps.receive())
            // Passing turns lets the second write queue behind the first (the dispatcher runs them in order); no clock is involved.
            repeat(4) { yield() }
            clock.advance(50.milliseconds)
            // Never taken into a gather: none of it left, so the caller has no link to end.
            assertEquals(WRITE_EXPIRED_UNSENT, second.await())
            sink.mode = Sink.Mode.Takes
            sink.finishHeld()
            assertEquals(2, first.await())
            assertSame(Sink.Mode.Takes, sink.mode)
        }

    @Test
    fun aDeadlineThatPassesAsTheGroupTakesTheFreeLinkSendsNothingAndTheLinkGoesOn() =
        runTest {
            val bell = Bell()
            val sink = Sink(Sink.Mode.Takes)
            // Rung from inside the write, as it is about to ask for the link.
            val asked =
                object : WriteTally by WriteTally.Off {
                    override fun writeCall(buffers: Int) = bell.ring()
                }
            val writer = PackingWriter(sink, asked) { c, r -> c.resumeWith(r) }.also { sink.writer = it }
            sink.start = GatherStart.AfterCallersTurn
            assertEquals(WRITE_EXPIRED_UNSENT, writer.writeGroupWithin(listOf(bytes("ab"), bytes("cd")), 5.seconds, bell))
            assertEquals(0, sink.gathers)
            sink.start = GatherStart.Now
            val next =
                async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroupWithin(listOf(bytes("ef"), bytes("g")), 5.seconds, bell) }
            assertTrue(next.isCompleted, "the link was not free")
            assertEquals(3, next.await())
        }

    // ── the bound passes: what of the write had left decides whether the link goes on ──────────────────────────────

    /** The rule: nothing of the write left (it waited behind another and was never given to the link), so the link goes on and the next write is taken. */
    @Test
    fun aBoundThatPassesWithNothingOfTheWriteTakenLetsTheLinkGoOnAndTheNextWriteWorks() =
        runTest {
            sink.mode = Sink.Mode.Holds
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("ab"), Duration.INFINITE, HandClock()) }
            yield()
            val clock = HandClock()
            val second = async { writer.writeWithin(bytes("cd"), 50.milliseconds, clock) }
            assertEquals(Nanos(50_000_000), clock.sleeps.receive())
            repeat(4) { yield() }
            clock.advance(50.milliseconds)
            assertEquals(WRITE_EXPIRED_UNSENT, second.await())
            sink.mode = Sink.Mode.Takes
            sink.finishHeld()
            assertEquals(2, first.await())
            val next = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("efg"), 5.seconds, HandClock()) }
            assertTrue(next.isCompleted, "the link was not free")
            assertEquals(3, next.await())
        }

    /** The rule: a part left, so the bound ends the link ([WRITE_EXPIRED]: the caller closes it, and its next write finds it closed). */
    @Test
    fun aBoundThatPassesWithAPartOfTheWriteTakenEndsTheLink() =
        runTest {
            sink.mode = Sink.Mode.TakesPartThenHolds
            val clock = HandClock()
            val write = async { writer.writeWithin(bytes("abcd"), 50.milliseconds, clock) }
            assertEquals(Nanos(50_000_000), clock.sleeps.receive())
            sink.held.await()
            clock.advance(50.milliseconds)
            assertEquals(WRITE_EXPIRED, write.await())
        }

    /**
     * CI run 52250186102 (Windows): the system took all of a write but its last bytes at once, and those left in the instant the bound
     * passed. The write was written whole when its caller left, the caller's resumption not yet run: the answer is the one for a part
     * out, never "none of it left" (the link would stay open under a Timeout that claimed nothing was sent).
     */
    @Test
    fun aWriteThatEndsWholeAsItsBoundPassesEndsTheLinkLikeAnyWriteWithBytesOut() =
        runTest {
            val resumptions = mutableListOf<() -> Unit>()
            val sink = Sink(Sink.Mode.Holds)
            val clock = HandClock()
            val writer = PackingWriter(sink) { c, r -> resumptions += { c.resumeWith(r) } }.also { sink.writer = it }
            val write = async { writer.writeWithin(bytes("abcd"), 5.seconds, clock) }
            assertEquals(Nanos(5_000_000_000), clock.sleeps.receive())
            sink.held.await()
            // The link finishes the write; its caller's resumption waits (it is never run); the bound passes first.
            sink.finishHeld()
            clock.advance(5.seconds)
            assertEquals(WRITE_EXPIRED, write.await())
            assertEquals(1, resumptions.size, "the caller's resumption was held back, as the case needs")
        }
}
