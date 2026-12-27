@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.FailureKind
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import com.ditchoom.sansio.replaycheck.replayCheck
import com.ditchoom.sansio.replaycheck.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun text(s: String): ReadBuffer = s.toReadBuffer()

/** No link was made. */
private val Unreachable = OfKind(FailureKind.noConnection)

/**
 * Replay recording ([Replaying]): every input a session's machine saw, in order and with its time, kept so that a fresh
 * machine fed them produces the same outputs and the same final state. Run on a [Tape], a transport that is a script, with
 * a clock that moves only when the test says.
 */
class ReplayRecordTests {
    private val clock = TapeClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
    private val echo = Echo()
    private val before = openSegmentCount()

    /** One long link: bytes in pieces, calls, a cancel, a kept slice and its release, a timer, a close, the end. */
    private fun scenario() {
        val run = echo.session.startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(64)
        clock.advanceTo(Nanos(10))
        val _ = link.offer(text("abcdefg"), Mark.None)
        val _ = link.flush(64)
        clock.advanceTo(Nanos(20))
        val _ = link.offer(text("h"), Mark.EndOfMessage)
        val _ = echo.say("hello")
        clock.advanceTo(Nanos(30))
        val _ = link.flush(64)
        val doomed = echo.say("never settled")
        assertEquals(Settle.Settled, echo.session.abandon(doomed))
        clock.advanceTo(Nanos(40))
        val _ = link.offer(text("KEEP"), Mark.None)
        val _ = link.flush(64)
        link.release(0, 4)
        val _ = link.flush(64)
        clock.advanceTo(Nanos(150))
        val _ = link.flush(7)
        echo.session.close(1.seconds, EndCode.None)
        val _ = link.flush(64)
        clock.advanceTo(Nanos(160))
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
    }

    @Test
    fun aFreshMachineFedTheRecordedInputsAnswersTheSame_andEndsInTheSameState() {
        scenario()
        val report = replayCheck(recorder.recording().all, echo.machines.log.toString(), Echo().rig)
        assertTrue(report.same, "$report")
        assertSame(Handed.Whole, recorder.finish())
        report.replayed.release()
        recorder.release()
        assertEquals(before, openSegmentCount(), "every copy is given back")
    }

    @Test
    fun theRecordingKeepsEachKindOfInputInTheOrderItHappened() {
        scenario()
        val kinds =
            recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<ReplayInput>()
                .map { it::class.simpleName }
        assertEquals("LinkOpened", kinds.first())
        assertEquals("DialAnswered", kinds.last())
        for (kind in listOf(
            "Arrived",
            "FlushBegan",
            "RoomGiven",
            "Reserved",
            "Submitted",
            "Abandoned",
            "Released",
            "CloseAsked",
            "LinkEnded",
        )) {
            assertTrue(kind in kinds, "no $kind in $kinds")
        }
        val seqs = recorder.recording().all.map { it.seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(List(seqs.size) { it.toLong() }, seqs, "none missing, none twice")
        val times = recorder.recording().all.map { it.at.raw }
        assertEquals(times.sorted(), times, "stamped in time")
        recorder.release()
    }

    @Test
    fun theTimeOfEveryTurnIsKept_aLateTimerIsLateAgain() {
        scenario()
        val turns =
            recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<FlushBegan>()
                .map { it.now.raw }
        assertTrue(150L in turns && 40L in turns, "$turns")
        recorder.release()
    }

    @Test
    fun aFreshMachineThatWasGivenLessAnswersDifferently_theCheckCanFail() {
        scenario()
        val all = recorder.recording().all
        val log = echo.machines.log.toString()
        for (
        (name, without) in
        listOf<Pair<String, (Recorded<Observed>) -> Boolean>>(
            "the bytes" to { it.fact is Arrived && (it.fact as Arrived).size > 0 },
            "a call" to { it.fact is Submitted },
            "a release" to { it.fact is Released },
            "a turn" to { it.fact is FlushBegan && (it.fact as FlushBegan).now.raw == 150L },
        )
        ) {
            val left = all.filterNot(without)
            val report = replayCheck(left, log, Echo().rig)
            assertFalse(report.same, "without $name the fresh machine did the same")
            report.replayed.release()
        }
        recorder.release()
    }

    @Test
    fun aCallThatDoesNotSayWhatItWasCannotBeReplayed_andTheCheckSaysSo() {
        val run = echo.session.startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(64)
        echo.session.reserve(Mute(), { error("full") }, { error("ended") }) { echo.session.submit(it).let { } }
        val _ = link.flush(64)
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        val report = replayCheck(recorder.recording().all, echo.machines.log.toString(), Echo().rig)
        assertFalse(report.same)
        assertTrue(report.differences.any { "did not say what it was" in it }, "$report")
        report.replayed.release()
        recorder.release()
    }

    @Test
    fun aRefusedDialAndAReconnectReplay() {
        val reconnect = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 50)) })
        val mine = Echo(reconnect)
        val run = mine.session.startOn(tape)
        tape.refuse(Unreachable)
        clock.advanceTo(Nanos(50))
        val link = tape.dial()
        link.open()
        val _ = link.flush(64)
        clock.advanceTo(Nanos(60))
        val _ = link.offer(text("abcd"), Mark.None)
        val _ = link.flush(64)
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        clock.advanceTo(Nanos(110))
        val again = tape.dial()
        again.open()
        val _ = again.flush(64)
        mine.session.close(1.seconds, EndCode.None)
        val _ = again.flush(64)
        again.end(End.PeerFinished)
        again.answer(End.PeerFinished)
        assertTrue(run.isOver)
        val kinds = recorder.recording().all.map { it.fact::class.simpleName }
        assertEquals(3, kinds.count { it == "DialAnswered" }, "$kinds")
        val report = replayCheck(recorder.recording().all, mine.machines.log.toString(), Echo(reconnect).rig)
        assertTrue(report.same, "$report")
        report.replayed.release()
        recorder.release()
    }

    @Test
    fun aRecordingThatFilledIsCut_andNeverLooksWhole_andItsBytesAreGivenBack() {
        val small = Recorder((12 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
        val cutTape = Tape(clock, Replaying.of(small, clock, BufferFactory.managed()))
        val mine = Echo()
        val run = mine.session.startOn(cutTape)
        val link = cutTape.dial()
        link.open()
        for (round in 1..30) {
            clock.advanceTo(Nanos(round * 10L))
            val _ = link.offer(text("wxyz"), Mark.None)
            val _ = link.flush(64)
        }
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        val cut = assertIs<Handed.CutAt>(small.finish())
        assertSame(CutWhy.BudgetSpent, cut.why)
        assertIs<Handed.CutAt>(small.recording().handed)
        assertTrue(small.used.inWholeBytes <= 12L * Recorder.ENTRY_BYTES, "the budget held: ${small.used}")
        assertTrue(small.recording().all.none { it.fact is LinkEnded || it.fact is DialAnswered }, "what came after the cut is not there")
        small.release()
        assertEquals(before, openSegmentCount())
    }

    @Test
    fun noFactPrintsTheBytesOrTheCallsItKeeps() {
        scenario()
        val printed = recorder.recording().all.joinToString("\n") { it.toString() }
        for (secret in listOf("abcdefg", "hello", "never settled", "KEEP")) {
            assertFalse(secret in printed, "a recording printed '$secret':\n$printed")
        }
        assertTrue("bytes=7 B" in printed || "7 B" in printed, printed)
        recorder.release()
    }

    @Test
    fun aTransportThatDoesNotReplayCostsASessionNothingAndKeepsNothing() {
        val off = Tape(clock)
        val mine = Echo()
        val run = mine.session.startOn(off)
        val link = off.dial()
        link.open()
        val _ = link.offer(text("abcd"), Mark.None)
        val _ = mine.say("x")
        val _ = link.flush(64)
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        assertEquals(0, recorder.recording().all.size)
        assertEquals(before, openSegmentCount())
    }
}
