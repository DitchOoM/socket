@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.native.runtime.NativeRuntimeApi::class,
    ExperimentalStdlibApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LookClock
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopStands
import com.ditchoom.io.LoopStepSeen
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopStepKind
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SeatNumber
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import platform.posix.EPERM
import platform.posix.POLLIN
import platform.posix.pipe
import platform.posix.sched_yield
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.native.runtime.GC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import com.ditchoom.sansio.Nanos as ClockNanos

/** What io_uring's loop leaves behind: its steps when it gave up, and the report of one that is stuck in the kernel. */
class RingLoopStepsTests {
    @Test
    fun aLoopThatGaveUpShowsItsLastSteps() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    failWaits(-EPERM)
                    liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5
                }
            withKernel(kernel) { engine ->
                assertFailsWith<IoUringFailure> { aPoll(engine) }
                val steps = engine.recorder.read().steps
                val last = steps.last { it.kind === LoopStepKind.LoopGaveUp }
                assertEquals(EPERM, last.result)
                assertTrue(steps.first().kind === LoopStepKind.LoopStarted || steps.size == LoopRecorder.LAST)
                val lastWait = steps.last { it.kind === LoopStepKind.WaitEnded }
                assertEquals(-EPERM, lastWait.result)
                val text = engine.lastSteps()
                assertTrue("loop-gave-up errno=$EPERM" in text, text)
                assertTrue("pause micros=64000" in text, text)
                assertTrue("loop-gave-up" in engine.diagnosticSnapshot(), "the failure report has no steps")
            }
        }

    private suspend fun aPoll(engine: IoUringEngine) =
        withEnds({ pipe(it) }) { readEnd, _ -> engine.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) } }

    /** Looks at the loop come when the test says. */
    private class Looks : Clock {
        private val wake = AtomicReference(LaneWake { })
        private val asked = AtomicInt(0)
        private var now = 0L

        override fun now() = ClockNanos(now)

        override suspend fun sleepUntil(time: ClockNanos) = throw UnsupportedOperationException("a look is a wake")

        override fun wakeAt(
            time: ClockNanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            this.wake.value = wake
            now = time.raw
            asked.value = 1
            return OneShot { }
        }

        fun come() {
            if (asked.compareAndSet(1, 0)) wake.value.wake()
        }
    }

    /** The kernel does not return from the loop's wait, and a caller hands the loop an operation meanwhile. */
    @Test
    fun aLoopTheKernelHoldsWithAnOperationInItsQueueIsToldOnce() =
        onAFreshRing {
            val looks = Looks()
            val told = AtomicReference<List<StuckLoop>>(emptyList())
            val held = AtomicInt(0)
            val kernel = ScriptedKernel()
            withKernel(kernel, LookClock(looks)) { engine ->
                val ticket =
                    engine.watch.tell(
                        object : LateLoopSink {
                            override fun late(report: LateLoop) = Unit

                            override fun stuck(report: StuckLoop) {
                                told.value += report
                            }
                        },
                    )
                kernel.onWait.value = {
                    if (held.compareAndSet(0, 1)) {
                        // On the loop's thread, inside its wait.
                        launch(Dispatchers.Default) { nop(engine) }
                        while (engine.submissionQueueIsEmpty) sched_yield()
                        repeat(LOOKS) { looks.come() }
                    }
                }
                nop(engine)
                val stuck = told.value.single()
                assertIs<LoopStands.InKernel>(stuck.stands)
                assertTrue(LoopDebt.Work in stuck.owes.all, "${stuck.owes}")
                assertIs<LoopStepSeen.WaitBegan>(stuck.steps.last(), "${stuck.steps}")
                ticket.stopped()
            }
        }

    @Test
    fun aStepAllocatesNothing() {
        val recorder = LoopRecorder()
        val ready = ReadyTokens(1).also { it.add(1, 1) }
        repeat(1_000) { recorder.submitted(it) }
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        val turns = 1_000_000
        val allocated: Long
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            GC.collect()
            val start = GC.lastGCInfo ?: error("no collection")
            repeat(turns) {
                recorder.turnBegan(it.toLong(), Nanos(it.toLong()))
                recorder.ringWaitBegan(1L)
                recorder.ringWaitEnded(0, Nanos(it.toLong()))
                recorder.submitted(it)
                recorder.waitEnded(ready, WakeCause.Readable, Nanos(it.toLong()))
                recorder.seatServed(SeatNumber.of(1), 1, 0)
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
        // Six million steps: one object a step would be six million. What idle threads allocate in the window is a few.
        assertTrue(allocated < 1_000, "$allocated objects for ${turns * 6} steps")
    }

    private companion object {
        const val HELD_OFF = 2L shl 30
        const val LOOKS = 5
    }
}
