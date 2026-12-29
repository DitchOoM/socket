@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.HeldOver
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.chunk.NotNow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Who reads a seat, when two want to and when the one that reads stops: each order forced by stepping the readers' dispatcher by hand, over the
 * real [SeatReader]. A deadline passes because the test says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WhoReadsTest {
    private val channel = ScriptedChannel()
    private val dues = Dues()
    private val reader = SeatReader(channel, CountingChunks(), CountingArms(), deadlines = dues)
    private val whoReads = WhoReads()
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + steps)

    private class Dues : ReadDeadlines {
        var latest = 0L

        override fun dueIn(timeout: Duration): Long = ++latest

        override fun arm(due: Long) = Unit

        override fun disarm() = Unit
    }

    private fun read(within: Duration = Duration.INFINITE) =
        scope.async { whoReads.reading { idOf(reader.read(within) { EndOfStream() }) } }.also { steps.runAll() }

    private fun idOf(buffer: PlatformBuffer): Int = buffer[0].toInt() - 1

    private fun receive() = whoReads.receiverTakes { reader.push(quietReceiver(), HeldOver.Nothing) { } }

    private fun nobodyReads() = assertEquals(true, whoReads.readOr(taken = { false }) { true }, "the reads were not given back")

    @Test
    fun aSecondReadIsRefusedAtOnceAndTheFirstGetsItsBytes() {
        val first = read()
        val second = read()
        assertIs<ReadInProgress>(second.getCompletionExceptionOrNull())
        assertSame(NotNow, whoReads.readOr(taken = { NotNow }) { error("two read at once") }, "a look beside a read is refused too")
        channel.send()
        reader.readable().let { }
        steps.runAll()
        assertEquals(0, first.getCompleted())
        nobodyReads()
    }

    @Test
    fun aReceiverIsRefusedWhileAReadWaitsAndHasTheConnectionOnceThatWasCancelled() {
        val waits = read()
        assertSame(PushInstall.Busy, receive())
        waits.cancel()
        assertSame(PushInstall.Busy, receive(), "the cancelled read has not run yet: the reads are still its")
        steps.runAll()
        assertTrue(waits.isCancelled)
        assertSame(PushInstall.Installed, receive())
    }

    @Test
    fun aReceiverHasTheConnectionForGood() {
        assertSame(PushInstall.Installed, receive())
        assertIs<ReadInProgress>(read().getCompletionExceptionOrNull())
        assertSame(PushInstall.Busy, receive())
        reader.fail(Closed)
        assertIs<ReadInProgress>(read().getCompletionExceptionOrNull(), "the receiver is told how it ended, no read is")
    }

    @Test
    fun aReadThatComesAsAReceiverIsPutInIsRefusedAndDoesNotWaitForIt() {
        val installed =
            whoReads.receiverTakes {
                // The receiver has the reads, and the connection does not have the receiver yet.
                assertIs<ReadInProgress>(read().getCompletionExceptionOrNull())
                reader.push(quietReceiver(), HeldOver.Nothing) { }
            }
        assertSame(PushInstall.Installed, installed)
    }

    @Test
    fun aReceiverOfAnEndedConnectionGivesTheReadsBackAndTheNextReadLearnsTheEnd() {
        reader.ended(StreamEnd.Known.PeerFinished)
        assertIs<PushInstall.Over>(receive())
        assertIs<EndOfStream>(read().getCompletionExceptionOrNull())
        nobodyReads()
    }

    @Test
    fun aReceiverThatThrowsAsItIsPutInGivesTheReadsBack() {
        assertFailsWith<EndOfStream> { whoReads.receiverTakes { throw EndOfStream() } }.let { }
        nobodyReads()
    }

    @Test
    fun aReadGivesTheReadsBackHoweverItEnds() {
        val late = read(within = 1.seconds)
        reader.expire(dues.latest, LocalStall.Observed.None)
        steps.runAll()
        assertIs<ReadDeadlineExpired>(late.getCompletionExceptionOrNull())
        nobodyReads()
        val waits = read()
        reader.fail(Closed)
        steps.runAll()
        assertSame<Throwable?>(Closed, waits.getCompletionExceptionOrNull())
        nobodyReads()
    }

    @Test
    fun givingBackWhatAnotherHasIsRefused() {
        assertFailsWith<NobodysReadGivenBack> { whoReads.givenBackBy(WhoReads.Reader.Caller) }.let { }
        receive().let { }
        assertFailsWith<NobodysReadGivenBack> { whoReads.givenBackBy(WhoReads.Reader.Caller) }.let { }
    }

    private object Closed : RuntimeException()
}
