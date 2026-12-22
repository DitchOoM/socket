@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.isClosedFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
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
    enum class Mode { Takes, Fails, Holds }

    lateinit var writer: PackingWriter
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
            Mode.Holds -> {
                heldBytes = total
                held.complete(Unit)
            }
        }
    }

    fun finishHeld() = writer.gatherDone(heldBytes)

    override fun takenCancelled() = Unit
}

class WriteWithinTests {
    private val sink = Sink(Sink.Mode.Takes)
    private val writer = PackingWriter(sink) { c, r -> c.resumeWith(r) }.also { sink.writer = it }

    @Test
    fun aLinkThatTakesTheBytesAtOnceAnswersWithoutSuspendingUnderAFiniteDeadline() =
        runTestNoTimeSkipping {
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("abcd"), 5.seconds, MonotonicClock) }
            assertTrue(write.isCompleted, "a write the link took at once suspended")
            assertEquals(4, write.await())
        }

    @Test
    fun anEmptyBufferWritesNothing() =
        runTestNoTimeSkipping {
            assertEquals(0, writer.writeWithin(bytes(""), 5.seconds, MonotonicClock))
            assertEquals(0, sink.gathers)
        }

    @Test
    fun aGatherThatFailsIsTheWritesFailure() =
        runTestNoTimeSkipping {
            sink.mode = Sink.Mode.Fails
            val write =
                async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.writeWithin(bytes("abcd"), 5.seconds, MonotonicClock) } }
            assertTrue(write.await().exceptionOrNull().isClosedFailure())
        }

    @Test
    fun aWriteTheLinkHoldsWaitsAndEndsWhenTheLinkTakesIt() =
        runTestNoTimeSkipping {
            sink.mode = Sink.Mode.Holds
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("abcd"), 5.seconds, MonotonicClock) }
            assertFalse(write.isCompleted)
            sink.finishHeld()
            assertEquals(4, write.await())
        }

    @Test
    fun aWriteTheLinkHoldsPastItsDeadlineAnswersExpired() =
        runTestNoTimeSkipping {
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
        runTestNoTimeSkipping {
            sink.mode = Sink.Mode.Holds
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.writeWithin(bytes("ab"), Duration.INFINITE, MonotonicClock) }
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
}
