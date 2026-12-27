package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.LocalStall
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What may happen to a read between the loop's delivery and its wake, which the loop holds until it was at the turn's other channels. */
@OptIn(ExperimentalCoroutinesApi::class)
class SeatReaderHeldWakeTest {
    private val held = ArrayList<CancellableContinuation<Unit>>()
    private val channel = ScriptedChannel()
    private val chunks = CountingChunks()
    private val arms = CountingArms()
    private val reader = SeatReader(channel, chunks, arms, wake = { held += it }, deadlines = CountingDeadlines())
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(steps + SupervisorJob())

    private fun idOf(buffer: PlatformBuffer): Int = buffer[0].toInt() - 1

    private fun read() = scope.async { idOf(reader.read(30.seconds) { EndOfStream() }) }

    /** The loop hands on what it held. */
    private fun handOn() {
        held.forEach { Wake.OffThisThread.wake(it) }
        held.clear()
        steps.runAll()
    }

    private fun deliveredAndHeld() =
        read().also {
            steps.runAll()
            channel.send(1)
            assertTrue(reader.readable())
            steps.runAll()
            assertEquals(1, held.size)
            assertFalse(it.isCompleted, "the read ended before its wake")
        }

    @Test
    fun aReadCancelledWhileItsWakeIsHeldLeavesItsBytesToTheNext() {
        val first = deliveredAndHeld()
        first.cancel()
        steps.runAll()
        val second = read()
        steps.runAll()
        assertEquals(0, second.getCompleted(), "the bytes were ahead: the next read needs no wake")
        handOn()
        assertTrue(first.isCancelled)
        assertEquals(emptyList(), chunks.freedWithBytes())
    }

    /** The late wake belongs to the read that is gone, and must not end the wait of the one after it. */
    @Test
    fun aHeldWakeOfACancelledReadDoesNotWakeTheReadThatWaitsNow() {
        val first = deliveredAndHeld()
        first.cancel()
        steps.runAll()
        read()
        steps.runAll()
        val third = read()
        steps.runAll()
        handOn()
        assertFalse(third.isCompleted)
        channel.send(1)
        assertTrue(reader.readable())
        handOn()
        assertEquals(1, third.getCompleted())
    }

    @Test
    fun aCloseWhileTheWakeIsHeldEndsTheReadAndGivesItsBytesBackOnce() {
        val read = deliveredAndHeld()
        reader.fail(EndOfStream())
        handOn()
        assertIs<EndOfStream>(read.getCompletionExceptionOrNull())
        assertEquals(listOf(1), chunks.given.filter { it.filled }.map { it.freeCount })
    }

    @Test
    fun aDeadlineThatFiresWhileTheWakeIsHeldLeavesTheReadItsBytes() {
        val read = deliveredAndHeld()
        reader.expire(1, LocalStall.Observed.None)
        handOn()
        assertEquals(0, read.getCompleted())
    }
}
