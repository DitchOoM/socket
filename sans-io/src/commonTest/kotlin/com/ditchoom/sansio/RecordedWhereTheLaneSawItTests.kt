@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import com.ditchoom.sansio.replaycheck.startOn
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What other threads do to a session is recorded where its lane saw it, and a call is described while its caller alone has it. */
class RecordedWhereTheLaneSawItTests {
    private val clock = TapeClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
    private val echo = Echo()

    @AfterTest
    fun release() = recorder.release()

    /** An operation whose memory goes back when its place is over, as a request's does. */
    private class Freed : Op() {
        var isFreed = false
        var saves = 0

        override fun save(into: CallBuilder) {
            check(!isFreed) { "said after its memory went back" }
            saves++
            into.kind("freed").let { }
        }

        override fun released() {
            isFreed = true
        }

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit
    }

    private fun Session.place(op: Op): Seq = reserve(op, { error("full") }, { error("ended") }) { it }

    private inline fun <reified F : ReplayFact> facts(): List<F> =
        recorder
            .recording()
            .all
            .map { it.fact }
            .filterIsInstance<F>()

    @Test
    fun aCallThatEndsBeforeItIsSubmittedIsNotReadAgain() {
        val _ = echo.session.startOn(tape)
        tape.dial().open()
        val op = Freed()
        val seq = echo.session.place(op)
        // Another thread gives the place up: what the call holds goes back at once.
        assertEquals(QueuedCancel.Cancelled, echo.session.cancelQueued(seq))
        assertTrue(op.isFreed)
        assertEquals(Submit.Gone, echo.session.submit(seq))
        assertEquals(1, op.saves)
    }

    @Test
    fun aTurnSaysTheCallsInTheOrderItTookThem_notTheOneTheyGotTheirNumbersIn() {
        val _ = echo.session.startOn(tape)
        val link = tape.dial()
        link.open()
        val first = echo.session.place(Freed())
        val second = echo.session.place(Freed())
        val third = echo.session.place(Freed())
        val _ = echo.session.submit(third)
        val _ = echo.session.submit(first)
        val _ = echo.session.submit(second)
        val _ = echo.session.cancelQueued(first)
        val _ = link.flush(64)
        assertEquals(
            "${third.raw}:Ran ${first.raw}:GivenUp ${second.raw}:Ran",
            facts<CallsTaken>().single { it.places.size > 0 }.places.toString(),
        )
    }

    @Test
    fun aCloseIsSeenByTheTurnAfterItAndNotByOneBefore() {
        val _ = echo.session.startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(64)
        echo.session.close(1.seconds, EndCode.None)
        assertEquals(0, facts<CloseSeen>().size)
        val _ = link.flush(64)
        val _ = link.flush(64)
        val all = recorder.recording().all.map { it.fact }
        assertEquals(1, facts<CloseSeen>().size)
        assertTrue(all.indexOfFirst { it is CloseAsked } < all.indexOfLast { it is FlushBegan }, "$all")
    }

    @Test
    fun aCallerThatLeavesSaysSoBeforeItDoes() {
        val _ = echo.session.startOn(tape)
        tape.dial().open()
        val seq = echo.session.place(Freed())
        val _ = echo.session.submit(seq)
        val _ = echo.session.abandon(seq)
        val all = recorder.recording().all.map { it.fact }
        val leaving = all.indexOfFirst { it is Leaving }
        assertTrue(leaving >= 0 && leaving < all.indexOfFirst { it is Abandoned }, "$all")
    }
}
