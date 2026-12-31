package com.ditchoom.quic.quiche.core.testing

import java.lang.ref.Reference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** [StallProbe] names what a stalled thread was doing: two stalls of known cause, each attributed to it. */
class StallProbeTests {
    @Test
    fun aReaderAsleepIsTimedWaitingWithNoCpuAndNotHeldBySafepoints() {
        // The sleep ends when the probe has seen it often enough, however late a busy runner lets the probe run (709 ms once on a CI Mac):
        // the probe asks for the queue's depth in every sample, right after the thread's state.
        val seenOften = CountDownLatch(1)
        val slept = CompletableFuture<LongArray>()
        val reader =
            Thread({
                spin(5)
                val from = System.nanoTime()
                val released = seenOften.await(60, TimeUnit.SECONDS)
                val to = System.nanoTime()
                if (released) {
                    slept.complete(
                        longArrayOf(from, to),
                    )
                } else {
                    slept.completeExceptionally(AssertionError("the probe took no samples"))
                }
            }, "stall-probe-sleeper")
        val asleep = AtomicInteger()
        val probe =
            StallProbe.start(
                reader,
                StallProbe.Queue.Depth {
                    if (reader.state == Thread.State.TIMED_WAITING && asleep.incrementAndGet() == SAMPLES_ASLEEP) seenOften.countDown()
                    0
                },
            )
        reader.start()
        val (from, to) = slept.get(90, TimeUnit.SECONDS)
        reader.join()
        val explanation = probe.stop().explain(from, to)
        println("[stall probe] sleep of ${(to - from) / 1_000_000} ms: $explanation")
        val stall = attributed(explanation)
        assertEquals(Thread.State.TIMED_WAITING, stall.dominant, "$stall")
        assertTrue(stall.targetCpuMicros < stall.windowMicros / 4, "the sleeper used CPU: $stall")
        // The JVM may pause during the sleep, for as long as it likes; that is told beside the state and changes nothing about it.
        val safepoints = assertIs<Safepoints.Logged>(stall.safepoints, "$stall")
        assertTrue(safepoints.overlapMicros <= stall.windowMicros, "safepoints covered more than the sleep: $stall")
    }

    @Test
    fun aSpinningReaderStoppedBySafepointsIsAttributedToThem() {
        val spinning = AtomicBoolean(true)
        val spins = AtomicLong()
        val reader =
            Thread({
                while (spinning.get()) spins.incrementAndGet()
            }, "stall-probe-spinner")
        reader.start()
        val probe = StallProbe.start(reader, StallProbe.Queue.Unseen)
        Thread.sleep(20)
        // A live heap for the full collections to mark, so each holds every thread at a safepoint for a while.
        val live = List(LIVE_ARRAYS) { LongArray(16) }
        val from = System.nanoTime()
        repeat(COLLECTIONS) { System.gc() }
        val to = System.nanoTime()
        Reference.reachabilityFence(live)
        Thread.sleep(5)
        spinning.set(false)
        reader.join()
        val explanation = probe.stop().explain(from, to)
        println("[stall probe] $explanation")
        // The safepoint attribution comes from the JVM's log, not from samples: the probe is held at the safepoint too.
        val safepoints = assertIs<Safepoints.Logged>(explanation.safepoints, "$explanation")
        val window = (to - from) / 1_000
        assertTrue(safepoints.overlapMicros >= window / 2, "safepoints covered under half the stall: $explanation")
        when (explanation) {
            is Explanation.Attributed -> assertEquals(Thread.State.RUNNABLE, explanation.stall.dominant, "$explanation")
            is Explanation.TooFewSamples -> Unit
        }
    }

    @Test
    fun aStallTooShortToHoldTwoSamplesIsTooFewSamplesNotAnError() {
        val probe = StallProbe.start(Thread.currentThread(), StallProbe.Queue.Unseen)
        Thread.sleep(5)
        // One microsecond: the sampler, 1 ms apart at best, cannot land two samples inside it.
        val from = System.nanoTime()
        val to = from + 1_000
        Thread.sleep(5)
        val explanation = assertIs<Explanation.TooFewSamples>(probe.stop().explain(from, to))
        assertTrue(explanation.samplesInAll >= 1, "the probe never sampled although start() returned: $explanation")
    }

    /** The stall attributed, or a failure carrying why it could not be. */
    private fun attributed(explanation: Explanation): Stall =
        when (explanation) {
            is Explanation.Attributed -> explanation.stall
            is Explanation.TooFewSamples -> fail("$explanation")
        }

    private fun spin(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < until) Thread.onSpinWait()
    }

    private companion object {
        const val LIVE_ARRAYS = 500_000
        const val COLLECTIONS = 3

        /** Of these the first may have begun before the sleep did; the others are inside it, more than [StallProbe.MIN_SAMPLES]. */
        const val SAMPLES_ASLEEP = 20
    }
}
