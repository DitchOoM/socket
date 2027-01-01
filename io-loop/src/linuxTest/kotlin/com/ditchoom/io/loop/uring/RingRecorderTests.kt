@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.native.runtime.NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.ring_rec_begin
import kotlinx.cinterop.plus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import platform.posix.EPERM
import platform.posix.usleep
import kotlin.concurrent.AtomicInt
import kotlin.native.runtime.GC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/** The recorder of the loop's last steps: what it keeps, what a reader is told, and what it costs a step. */
class RingRecorderTests {
    private fun copied(read: RecordingRead): RecordingRead.Copied = assertIs<RecordingRead.Copied>(read)

    @Test
    fun aRingThatWrappedKeepsTheLastStepsInOrderAndNothingOlder() {
        val recorder = RingRecorder()
        try {
            val written = RingRecorder.CAPACITY * 2 + 276
            repeat(written) { recorder.submitted(it) }
            val read = copied(recorder.snapshot())
            assertEquals(0, read.torn)
            assertEquals(RingRecorder.CAPACITY, read.steps.size)
            assertEquals((written - RingRecorder.CAPACITY until written).map { it.toLong() }, read.steps.map { it.number })
            // The data is the step's own: the result written with step n is n.
            assertTrue(read.steps.all { it.result.toLong() == it.number && it.kind === RingStepKind.Submit })
        } finally {
            recorder.close()
        }
    }

    @Test
    fun aStepCarriesItsKindTurnResultArgumentAndTime() {
        val recorder = RingRecorder()
        try {
            recorder.turnBegan(41)
            recorder.waitBegan(1_000_000_000L)
            recorder.waitEnded(1_000_000_000L, -62)
            val steps = copied(recorder.snapshot()).steps
            assertEquals(
                listOf<RingStepKind>(RingStepKind.TurnBegan, RingStepKind.WaitBegan, RingStepKind.WaitEnded),
                steps.map { it.kind },
            )
            assertTrue(steps.all { it.turn == 41L })
            assertEquals(-62, steps[2].result)
            assertEquals(1_000_000_000L, steps[2].argument)
            assertTrue(steps[0].nanos > 0 && steps[0].nanos <= steps[1].nanos && steps[1].nanos <= steps[2].nanos)
        } finally {
            recorder.close()
        }
    }

    @Test
    fun everyKindComesBackFromItsCode() {
        // A kind added without a line here does not compile: the when has no else.
        fun known(kind: RingStepKind): RingStepKind =
            when (kind) {
                RingStepKind.LoopStarted, RingStepKind.LoopStopped, RingStepKind.LoopGaveUp, RingStepKind.LoopThrew,
                RingStepKind.TurnBegan, RingStepKind.QueueDrained, RingStepKind.Submit, RingStepKind.WaitBegan,
                RingStepKind.WaitEnded, RingStepKind.Reap, RingStepKind.CancelBegan, RingStepKind.CancelEnded, RingStepKind.Pause,
                -> kind
            }
        val kinds =
            listOf(
                RingStepKind.LoopStarted,
                RingStepKind.LoopStopped,
                RingStepKind.LoopGaveUp,
                RingStepKind.LoopThrew,
                RingStepKind.TurnBegan,
                RingStepKind.QueueDrained,
                RingStepKind.Submit,
                RingStepKind.WaitBegan,
                RingStepKind.WaitEnded,
                RingStepKind.Reap,
                RingStepKind.CancelBegan,
                RingStepKind.CancelEnded,
                RingStepKind.Pause,
            )
        assertEquals(kinds.size, kinds.map { it.code }.toSet().size, "a code is another kind's")
        for (kind in kinds) assertTrue(RingStepKind.of(known(kind).code) === kind)
    }

    @Test
    fun anEntryAWriterOverwroteWhileItWasCopiedIsToldAndNeverShownAsTrue() {
        val recorder = RingRecorder()
        try {
            repeat(10) { recorder.submitted(it) }
            var step = 10
            // At slot 3 the writer laps the whole ring: the entry that was copied is no longer there when its number is looked at again.
            val read =
                copied(
                    recorder.snapshot { slot ->
                        if (slot == 3) repeat(RingRecorder.CAPACITY) { recorder.submitted(step++) }
                    },
                )
            assertEquals(1, read.torn)
            assertTrue(read.steps.none { it.number == 3L }, "the torn step was shown")
            assertTrue(read.steps.all { it.result.toLong() == it.number }, "a step was shown with another step's data")
        } finally {
            recorder.close()
        }
    }

    @Test
    fun anEntryThatIsBeingWrittenIsToldAndNotShown() {
        val recorder = RingRecorder()
        try {
            repeat(5) { recorder.submitted(it) }
            // The writer has marked entry 2 and not yet stored its data.
            ring_rec_begin(recorder.entries + 2L * RingRecorder.WORDS)
            val read = copied(recorder.snapshot())
            assertEquals(1, read.torn)
            assertEquals(listOf(0L, 1L, 3L, 4L), read.steps.map { it.number })
        } finally {
            recorder.close()
        }
    }

    @Test
    fun theMemoryIsNotFreedWhileAReaderReads() {
        val recorder = RingRecorder()
        repeat(3) { recorder.submitted(it) }
        val closed = AtomicInt(0)
        val read =
            copied(
                recorder.snapshot { slot ->
                    if (slot == 0) {
                        CoroutineScope(Dispatchers.Default).launch {
                            recorder.close()
                            closed.value = 1
                        }
                        usleep(200_000u)
                        assertEquals(0, closed.value, "the memory was freed under a reader")
                    }
                },
            )
        assertEquals(3, read.steps.size)
        while (closed.value == 0) usleep(1_000u)
        assertIs<RecordingRead.Freed>(recorder.snapshot())
    }

    @Test
    fun aLoopThatGaveUpShowsItsLastSteps() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    failWaits(-EPERM)
                    liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5
                }
            withKernel(kernel) { engine ->
                withEnds({ platform.posix.pipe(it) }) { readEnd, _ ->
                    assertFailsWith<IoUringFailure> {
                        engine.submitAndWait { sqe, _ ->
                            com.ditchoom.io.loop.uring.linux
                                .io_uring_prep_poll_add(sqe, readEnd, platform.posix.POLLIN.toUInt())
                        }
                    }
                }
                val steps = copied(engine.recorder.snapshot()).steps
                val last = steps.last { it.kind === RingStepKind.LoopGaveUp }
                assertEquals(EPERM, last.result)
                assertTrue(steps.first().kind === RingStepKind.LoopStarted || steps.size == RingRecorder.CAPACITY)
                val lastWait = steps.last { it.kind === RingStepKind.WaitEnded }
                assertEquals(-EPERM, lastWait.result)
                val text = engine.recorder.describe()
                assertTrue("loop-gave-up errno=$EPERM" in text, text)
                assertTrue("pause micros=64000" in text, text)
                assertTrue("loop-gave-up" in engine.diagnosticSnapshot(), "the failure report has no steps")
            }
        }

    @Test
    fun aStepAllocatesNothing() {
        val recorder = RingRecorder()
        try {
            repeat(1_000) { recorder.submitted(it) }
            val interval = GC.regularGCInterval
            val least = GC.minHeapBytes
            val steps = 1_000_000
            val allocated: Long
            try {
                GC.regularGCInterval = Duration.INFINITE
                GC.minHeapBytes = HELD_OFF
                GC.collect()
                GC.collect()
                val start = GC.lastGCInfo ?: error("no collection")
                repeat(steps) {
                    recorder.turnBegan(it.toLong())
                    recorder.waitBegan(1L)
                    recorder.waitEnded(1L, 0)
                    recorder.submitted(it)
                }
                GC.collect()
                val end = GC.lastGCInfo ?: error("no collection")
                check(end.epoch == start.epoch + 1) { "another collection ran in the window" }
                allocated =
                    end.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount } - start.sweepStatistics.values.sumOf { it.keptCount }
            } finally {
                GC.minHeapBytes = least
                GC.regularGCInterval = interval
            }
            // 4 million steps: one object a step would be 4 million. What idle threads allocate in the window is a few.
            assertTrue(allocated < 1_000, "$allocated objects for ${steps * 4} steps")
        } finally {
            recorder.close()
        }
    }

    private companion object {
        const val HELD_OFF = 2L shl 30
    }
}
