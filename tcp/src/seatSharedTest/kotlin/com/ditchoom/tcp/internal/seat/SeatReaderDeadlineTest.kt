package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.LocalStall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A read deadline that counts: [arms] and [disarms] are the loop's work a wait costs; the test fires it by hand. */
@OptIn(ExperimentalAtomicApi::class)
internal class CountingDeadlines : ReadDeadlines {
    val arms = AtomicInt(0)
    val disarms = AtomicInt(0)
    private val last = AtomicInt(0)

    override fun dueIn(timeout: Duration): Long = last.incrementAndFetch().toLong()

    override fun arm(due: Long) {
        arms.incrementAndFetch()
    }

    override fun disarm() {
        disarms.incrementAndFetch()
    }
}

/**
 * [SeatReader]'s deadline against a wake, each ordering forced by stepping the reader's dispatcher by hand and calling
 * the loop's side ([SeatReader.expire], [SeatReader.readable]) at a chosen moment. No timing.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
class SeatReaderDeadlineTest {
    private val channel = ScriptedChannel()
    private val chunks = CountingChunks()
    private val arms = CountingArms()
    private val deadlines = CountingDeadlines()
    private val reader = SeatReader(channel, chunks, arms, deadlines = deadlines)
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(steps + SupervisorJob())
    private val stall = LocalStall.Observed.None

    private fun idOf(buffer: PlatformBuffer): Int = buffer[0].toInt() - 1

    private fun read() = scope.async { idOf(reader.read(30.seconds) { EndOfStream() }) }

    @Test
    fun aReadThatFindsBytesNeverArmsItsDeadline() {
        channel.send(1)
        val read = read()
        steps.runAll()
        assertEquals(0, read.getCompleted())
        assertEquals(0, deadlines.arms.load())
        assertEquals(0, deadlines.disarms.load())
    }

    @Test
    fun aWaitArmsOnceAndDisarmsWhenTheLoopWakesIt() {
        val read = read()
        steps.runAll()
        assertEquals(1, deadlines.arms.load())
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertEquals(0, read.getCompleted())
        assertEquals(1, deadlines.disarms.load(), "the wake took the deadline back")
    }

    @Test
    fun aDeadlineThatFiresWhileTheReaderWaitsEndsItAndTheNextReadGetsTheBytesTheLoopReadMeanwhile() {
        val first = read()
        steps.runAll()
        reader.expire(1, stall)
        // The loop reads for the abandoned wait before the reader's dispatcher ran it.
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertFailsWith<ReadDeadlineExpired> { first.getCompleted() }
        val second = read()
        steps.runAll()
        assertEquals(0, second.getCompleted(), "the chunk read for the timed-out wait is the next read's")
        assertEquals(emptyList(), chunks.freedWithBytes())
    }

    /**
     * A read that begins its wait without a look, with bytes there already, and whose deadline passes before the loop polled: the bytes were
     * there when it began, so they are its answer.
     */
    @Test
    fun aDeadlineThatFiresBeforeTheLoopPolledFindsTheBytesThatWereThereAsTheReadBegan() {
        val first = read()
        steps.runAll()
        channel.send(1)
        assertTrue(reader.readable())
        steps.runAll()
        assertEquals(0, first.getCompleted())
        channel.send(1)
        val second = read()
        steps.runAll()
        reader.expire(2, stall)
        steps.runAll()
        assertEquals(1, second.getCompleted(), "the read ended with a timeout though its bytes had arrived before it began")
    }

    @Test
    fun aDeadlineThatFiresAfterTheLoopDeliveredDoesNothing() {
        val read = read()
        steps.runAll()
        channel.send(1)
        reader.readable()
        // Delivered; the reader has not run yet. The deadline falls due now.
        reader.expire(1, stall)
        steps.runAll()
        assertEquals(0, read.getCompleted(), "bytes in hand are not a timeout")
    }

    @Test
    fun aDeadlineOfAnEarlierWaitThatFiresLateLeavesTheNextWaitAlone() {
        val first = read()
        steps.runAll()
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertEquals(0, first.getCompleted())
        val second = read()
        steps.runAll()
        // The first wait's deadline (due 1) was disarmed too late to stop a fire already queued: it names a wait that is over.
        reader.expire(1, stall)
        steps.runAll()
        assertTrue(second.isActive, "the stale deadline ended a wait it did not name")
        reader.expire(2, stall)
        steps.runAll()
        assertFailsWith<ReadDeadlineExpired> { second.getCompleted() }
    }

    @Test
    fun aReadCancelledBeforeItsDeadlineFiresIsNotTimedOut() {
        val read = read()
        steps.runAll()
        read.cancel()
        reader.expire(1, stall)
        steps.runAll()
        assertTrue(read.isCancelled)
        assertEquals(1, deadlines.disarms.load())
        // A deadline that lost to a cancellation leaves the next read a clean wait.
        val next = read()
        steps.runAll()
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertEquals(0, next.getCompleted())
    }
}
