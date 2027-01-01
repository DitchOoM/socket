@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.ETIME
import platform.posix.POLLIN
import platform.posix.getenv
import platform.posix.pipe
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a turn of the ring's loop costs, for the A/B of a change to the loop (docs/perf-log.md). Only with `RING_BENCH=1`: it prints one
 * line, `RING-BENCH turn_ns=... nop_seq_ns=... nop_par_ns=...`.
 *
 * - turn_ns: a loop whose wait answers at once, so a turn is the loop's own work and nothing else.
 * - nop_seq_ns: a `nop` after a `nop`, each awaited, on the real kernel: the turn plus the wake-up of a sleeping loop.
 * - nop_par_ns: 64 callers at once, so turns carry many operations.
 */
class RingLoopCostBench {
    /** A kernel whose wait returns at once: nothing rests, so the time of a turn is what the loop does. */
    private class ImmediateKernel : RingKernel {
        /** Cleared before the loop is stopped: a loop that ends reads its completions, which only the kernel's own wait posts. */
        val immediate = AtomicInt(1)

        override fun submit(ring: CPointer<io_uring>): Int = RealRingKernel.submit(ring)

        override fun wait(
            ring: CPointer<io_uring>,
            completion: CPointer<CPointerVar<io_uring_cqe>>,
            timeout: CPointer<__kernel_timespec>,
        ): Int = if (immediate.value == 1) -ETIME else RealRingKernel.wait(ring, completion, timeout)

        override fun reap(ring: CPointer<io_uring>): Int = RealRingKernel.reap(ring)

        override fun pause(micros: Int) = RealRingKernel.pause(micros)

        override fun cancelNow(
            ring: CPointer<io_uring>,
            userData: Long,
            patience: KernelWait,
        ): Int = RealRingKernel.cancelNow(ring, userData, patience)
    }

    @Test
    fun costOfATurn() {
        if (getenv("RING_BENCH")?.toKString() != "1") return
        runBlocking {
            val turnNanos = turnCost()
            val seq = nopCost(callers = 1, each = 100_000)
            val par = nopCost(callers = 64, each = 2_000)
            println("RING-BENCH turn_ns=$turnNanos nop_seq_ns=$seq nop_par_ns=$par")
        }
    }

    private suspend fun turnCost(): Long {
        val kernel = ImmediateKernel()
        val engine = IoUringEngine(kernel, IoUringManager.engine.queueInit)
        val fds = nativeHeap.allocArray<IntVar>(2)
        try {
            check(pipe(fds) == 0)
            val parked =
                GlobalScope.launch(Dispatchers.Default) {
                    engine.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, fds[0], POLLIN.toUInt()) }
                }
            delay(1.seconds)
            val turnsThen = engine.loopTurns
            val began = TimeSource.Monotonic.markNow()
            delay(3.seconds)
            val turns = engine.loopTurns - turnsThen
            val elapsed = began.elapsedNow().inWholeNanoseconds
            kernel.immediate.value = 0
            engine.cleanup()
            parked.join()
            return elapsed / turns
        } finally {
            platform.posix.close(fds[0])
            platform.posix.close(fds[1])
            nativeHeap.free(fds)
        }
    }

    private suspend fun nopCost(
        callers: Int,
        each: Int,
    ): Long {
        val engine = IoUringManager.engine
        repeat(5_000) { engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } }
        val began = TimeSource.Monotonic.markNow()
        coroutineScope {
            repeat(callers) { launch(Dispatchers.Default) { repeat(each) { engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } } } }
        }
        return began.elapsedNow().inWholeNanoseconds / (callers.toLong() * each)
    }
}
