package com.ditchoom.io.loop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The recorder of a loop's last steps: what it keeps and what a reader is told. */
class LoopRecorderTests {
    private val recorder = LoopRecorder()

    @Test
    fun aRingThatWrappedKeepsTheLastStepsInOrderAndNothingOlder() {
        val written = LoopRecorder.LAST * 2 + 276
        repeat(written) { recorder.submitted(it) }
        val read = recorder.read()
        assertEquals(0, read.torn)
        assertEquals(LoopRecorder.LAST, read.steps.size)
        assertEquals(written.toLong(), read.written)
        assertFalse(read.isEverything, "most of it was let go of")
        assertEquals((written - LoopRecorder.LAST until written).map { it.toLong() }, read.steps.map { it.number })
        // The data is the step's own: the result written with step n is n.
        assertTrue(read.steps.all { it.result.toLong() == it.number && it.kind === LoopStepKind.Submit })
    }

    @Test
    fun aStepCarriesItsKindTurnSeatResultArgumentAndTime() {
        val ready = ReadyTokens(2).also { it.add(7, Ops.READ_AND_WRITE) }
        val recorder = LoopRecorder.whole(doublings = 3)
        recorder.turnBegan(41, Nanos(100))
        recorder.waitBegan(SleepPlan.Await, NextDue.at(5_000))
        recorder.waitEnded(ready, WakeCause.Readable, Nanos(200))
        recorder.seatServed(SeatNumber.of(7), -3, 12)
        val steps = recorder.read().steps
        assertEquals(
            listOf<LoopStepKind>(
                LoopStepKind.TurnBegan,
                LoopStepKind.WaitBegan,
                LoopStepKind.WaitEnded,
                LoopStepKind.SeatReady,
                LoopStepKind.SeatServed,
            ),
            steps.map { it.kind },
        )
        assertTrue(steps.all { it.turn == 41L })
        assertEquals(listOf(100L, 100L, 200L, 200L, 200L), steps.map { it.at.value }, "a step carries the loop's last reading")
        assertEquals(5_000L, steps[1].argument)
        assertEquals(1, steps[2].result)
        assertEquals(SeatNumber.None, steps[2].seat)
        assertEquals(SeatNumber.of(7), steps[3].seat)
        assertEquals(Ops.READ_AND_WRITE, steps[3].result)
        assertEquals(-3, steps[4].result, "a negative result stays one beside its seat")
        assertEquals(12L, steps[4].argument)
    }

    /** Each step costs the loop: the process's recorders name a seat as it is served, and count the others. */
    @Test
    fun theLastStepsCountTheSeatsThatAWaitNamed() {
        val ready = ReadyTokens(3).also { for (seat in 1..3) it.add(seat, 1) }
        recorder.waitEnded(ready, WakeCause.Readable, Nanos(200))
        val step = recorder.read().steps.single()
        assertSame(LoopStepKind.WaitEnded, step.kind)
        assertEquals(3, step.result)
    }

    private object Ops {
        const val READ_AND_WRITE = 5
    }

    @Test
    fun everyKindComesBackFromItsCode() {
        // A kind added without a line here does not compile: the when has no else.
        fun known(kind: LoopStepKind): LoopStepKind =
            when (kind) {
                LoopStepKind.Unreadable, LoopStepKind.LoopStarted, LoopStepKind.LoopStopped, LoopStepKind.LoopGaveUp,
                LoopStepKind.LoopThrew, LoopStepKind.TurnBegan, LoopStepKind.WorkTaken, LoopStepKind.WorkRan,
                LoopStepKind.WaitBegan, LoopStepKind.LookBegan, LoopStepKind.WaitEnded, LoopStepKind.SeatReady,
                LoopStepKind.SeatServed, LoopStepKind.HandlersRun, LoopStepKind.CalledBack, LoopStepKind.ClockRead,
                LoopStepKind.OwnWork, LoopStepKind.QueueDrained, LoopStepKind.Submit, LoopStepKind.Reap, LoopStepKind.CancelBegan,
                LoopStepKind.CancelEnded, LoopStepKind.Pause,
                -> kind
            }
        val codes = 0 until KINDS
        val kinds = codes.map { known(LoopStepKind.of(it)) }
        assertEquals(codes.toList(), kinds.map { it.code }, "a code is another kind's")
        assertEquals(KINDS, kinds.toSet().size)
    }

    @Test
    fun anEntryAWriterOverwroteWhileItWasCopiedIsToldAndNeverShownAsTrue() {
        repeat(10) { recorder.submitted(it) }
        var step = 10
        // At slot 3 the writer laps the whole ring: the entry that was copied is no longer there when its number is looked at again.
        val read = recorder.read { slot -> if (slot == 3) repeat(LoopRecorder.LAST) { recorder.submitted(step++) } }
        assertEquals(1, read.torn)
        assertTrue(read.steps.none { it.number == 3L }, "the torn step was shown")
        assertTrue(read.steps.all { it.result.toLong() == it.number }, "a step was shown with another step's data")
    }

    @Test
    fun anEntryThatIsBeingWrittenIsToldAndNotShown() {
        repeat(5) { recorder.submitted(it) }
        // The writer has marked entry 2 and not yet stored its data.
        recorder.store.begin(2)
        val read = recorder.read()
        assertEquals(1, read.torn)
        assertEquals(listOf(0L, 1L, 3L, 4L), read.steps.map { it.number })
    }

    @Test
    fun theNewestStepIsFoundWhereverTheRingStands() {
        assertSame(LastStep.NoneYet, recorder.lastStep())
        for (number in 0L until LoopRecorder.LAST * 2L + 3) {
            recorder.submitted(number.toInt())
            assertEquals(number, assertIs<LastStep.At>(recorder.lastStep()).step.number)
        }
        // The next entry is marked as being written: the loop moves.
        recorder.store.begin(3)
        assertSame(LastStep.Moving, recorder.lastStep())
    }

    @Test
    fun aWholeRecordingSaysThatItIsOneUntilItRunsOver() {
        val whole = LoopRecorder.whole(doublings = 3)
        repeat(8) { whole.submitted(it) }
        assertTrue(whole.read().isEverything)
        whole.submitted(8)
        assertFalse(whole.read().isEverything)
    }

    @Test
    fun onlyAWholeRecordingKeepsWhatTheClockSaid() {
        val whole = LoopRecorder.whole(doublings = 3)
        for (one in listOf(recorder, whole)) {
            one.loopStarted(Nanos(1))
            assertEquals(5L, one.noting { Nanos(5) }.now().value)
        }
        assertTrue(recorder.read().steps.none { it.kind === LoopStepKind.ClockRead }, "the process's loops pay nothing for a reading")
        assertEquals(
            5L,
            whole
                .read()
                .steps
                .last { it.kind === LoopStepKind.ClockRead }
                .argument,
        )
    }

    @Test
    fun aReportSaysWhatEachStepWasAndHowLongAgo() {
        recorder.loopStarted(Nanos(0))
        recorder.turnBegan(1, Nanos(2_000_000))
        recorder.waitBegan(SleepPlan.Await, NextDue.None)
        recorder.waitEnded(ReadyTokens(1).also { it.add(3, 1) }, WakeCause.Readable, Nanos(3_000_000))
        recorder.seatServed(SeatNumber.of(3), 1, 0)
        val text = recorder.read().text(Nanos(5_000_000))
        assertTrue("turn 1 3000us ago turn-began" in text, text)
        assertTrue("wait-began until=woken" in text, text)
        assertTrue("turn 1 2000us ago seat-served seat 3 ops=1 waiting=0" in text, text)
        assertTrue("thread ${currentThreadNumber()}" in text, text)
    }

    private companion object {
        const val KINDS = 23
    }
}
