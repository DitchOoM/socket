@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * What dialing again promises survives every way a loss is made of a failure, and a recorded cause cannot nest: a loss takes its retry from
 * its cause in one place ([End.Lost]'s constructor), and the cause's type holds no end.
 */
class LossCauseRetryTests {
    private class SaysNotAsIs :
        Unavailable,
        FailureFacts {
        override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Peer
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.NotAsIs
    }

    private fun giveUp(end: Failure): Boolean = Reconnect.Exponential.decide(end, 1, Nanos(0)).fold({ true }, { false })

    private fun retryOf(failure: Failure): FailureFacts.Retry = assertIs<End.Lost>(failure.asEnd()).retry

    @Test
    fun aFailureMadeALossKeepsWhatItSaysOfDialingAgain() {
        assertEquals(FailureFacts.Retry.NotAsIs, retryOf(object : Rejected {}))
        assertEquals(FailureFacts.Retry.NotAsIs, retryOf(SaysNotAsIs()))
        assertEquals(FailureFacts.Retry.Transient, retryOf(object : Unavailable {}))
    }

    @Test
    fun theLossOfARejectedFailureIsDecidedAsTheFailureIs() {
        val rejected = object : Rejected {}
        assertEquals(giveUp(rejected), giveUp(rejected.asEnd()))
        assertEquals(true, giveUp(rejected.asEnd()))
    }

    @Test
    fun aLossWithACauseConstructedByHandTakesTheSameAdvice() {
        assertEquals(FailureFacts.Retry.NotAsIs, End.Lost(LossKind.Other, LossCause.Failed(object : Rejected {})).retry)
        assertEquals(FailureFacts.Retry.NotAsIs, End.Lost(LossKind.Other, LossCause.Failed(SaysNotAsIs())).retry)
    }

    private fun roundTrip(end: Failure): Failure {
        val bytes = BufferFactory.managed().allocate(256.bytes)
        val sink =
            object : FileSink() {
                override fun byte(v: Int) {
                    bytes.writeByte(v.toByte())
                }

                override fun content(
                    size: Int,
                    fill: (WriteBuffer) -> Unit,
                ) = fill(bytes)
            }
        FailureCodec.write(sink, end)
        bytes.resetForRead()
        return FailureCodec.read(Cursor(bytes, 0, bytes.remaining()), RecordingFile.VERSION)
    }

    @Test
    fun aRecordedLossWithACauseKeepsItsAdvice() {
        for (cause in listOf(object : Rejected {}, SaysNotAsIs(), object : Unavailable {})) {
            val lost = cause.asEnd()
            assertEquals(giveUp(lost), giveUp(roundTrip(lost)), "$lost")
            assertEquals(retryOf(cause), retryOf(roundTrip(lost)), "$lost")
        }
    }

    /** A failure read back from a recording and made a loss, as a replay's stream does it: the advice comes with it, through a second file too. */
    @Test
    fun aReplayedFailureMadeALossKeepsItsAdvice() {
        for (failure in listOf(object : Rejected {}, SaysNotAsIs(), object : Unavailable {})) {
            val replayed = roundTrip(failure).asEnd()
            assertEquals(retryOf(failure), assertIs<End.Lost>(replayed).retry, "$failure")
            assertEquals(retryOf(failure), assertIs<End.Lost>(roundTrip(replayed)).retry, "$failure")
        }
    }

    @Test
    fun aFileThatNestsCausesDeeplyIsDamagedAndNotAStackOverflow() {
        // A loss for a cause (kind 15), its loss kind 0, again and again.
        val bytes = BufferFactory.managed().allocate(200_000.bytes)
        repeat(100_000) {
            bytes.writeByte(15)
            bytes.writeByte(0)
        }
        bytes.resetForRead()
        assertFailsWith<Damage> { FailureCodec.read(Cursor(bytes, 0, bytes.remaining()), RecordingFile.VERSION) }
    }
}
