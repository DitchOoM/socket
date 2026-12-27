@file:OptIn(ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Wait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The kind of a failure survives every way a loss is made of a failure, and a recorded cause cannot nest: a loss takes its kind from
 * its cause in one place ([End.Lost]'s constructor), and a loss behind a loss is the loss it began with.
 */
class RecordedKindTests {
    /** One failure of each answer about dialing again, and one of each kind that carries something. */
    private val failures =
        listOf(
            OfKind(FailureKind.wrongCall),
            OfKind(FailureKind.noConnection),
            OfKind(FailureKind.busy(Wait.AtLeast(3.seconds))),
            OfKind(FailureKind.notSecure),
            OfKind(FailureKind.needsUser(UserAction.AllowCellular)),
            OfKind(FailureKind.loginNeeded),
            AnswerOfKind(FailureKind.declined),
        )

    private fun giveUp(end: Failure): Boolean = Reconnect.Exponential.decide(end, 1, Nanos(0)).fold({ true }, { false })

    @Test
    fun aFailureMadeALossKeepsItsKind() {
        for (failure in failures) assertEquals(failure.kind, assertIs<End.Lost>(failure.asEnd()).kind)
    }

    @Test
    fun theLossOfAFailureThatEndsASessionEndsItToo() {
        for (failure in listOf(OfKind(FailureKind.wrongCall), OfKind(FailureKind.loginNeeded))) {
            assertEquals(true, giveUp(failure))
            assertEquals(true, giveUp(failure.asEnd()))
        }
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

    /** Live, read back, and read back from a second file: the same text, the same kind, the same decision. */
    @Test
    fun aRecordedFailureKeepsItsKind() {
        val violation = RecordedViolation("broke", RawCode(1), SpecRef("s"), "p", FrameKind.None, FailureKind.tooSlow)
        val coded =
            listOf(FailureKind.busy, FailureKind.declined, FailureKind.noConnection).flatMap {
                listOf(End.PeerReset(RawCode.recorded(7, it)), End.PeerClosed(RawCode.recorded(7, it), PeerReason.of("bye")))
            }
        val kinds =
            listOf(FailureKind.offline, FailureKind.tooSlow, FailureKind.busy, FailureKind.peerBroken, FailureKind.stopped) +
                FailureKind.unexpected
        for (live in failures + failures.map { it.asEnd() } + kinds.map { OfKind(it) } + violation + coded) {
            val once = roundTrip(live)
            for (read in listOf(once, roundTrip(once))) {
                assertEquals("$live", "$read")
                assertEquals(live.kind, read.kind, "$live")
                assertEquals(live.isDialedSlowly, read.isDialedSlowly, "$live")
                assertEquals(giveUp(live), giveUp(read), "$live")
            }
        }
    }

    /** What a replay makes of a failure read back, a stream's end, has its kind too. */
    @Test
    fun aReplayedFailureMadeALossKeepsItsKind() {
        for (failure in failures) assertEquals(failure.kind, roundTrip(roundTrip(failure).asEnd()).kind)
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
