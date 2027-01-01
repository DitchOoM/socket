@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import platform.posix.POLLIN
import platform.posix.getenv
import platform.posix.pipe
import kotlin.test.Test

/**
 * The self-test of the evidence a hung native test leaves. Each test hangs on purpose, in one of three forms, and only when
 * `RING_HANG_ON_PURPOSE` names it; in a normal run every one of them ends at once. Run one with the run's hang watchdog switched on
 * and short (`-PtestNoProgressSeconds=20 -PtestNoProgressSpacing=5 -PtestHangEnds=true`) and `RING_STUCK_AFTER_SECONDS=10`, then look
 * in `io-loop/build/core-flight/hang` for what is left.
 */
class HangOnPurposeTests {
    @Test
    fun theLoopSleepsForEverWithACallerWaiting() =
        onAFreshRing {
            if (!asked("sleeps")) return@onAFreshRing
            withKernel(ScriptedKernel().apply { hang.value = Hang.WaitSleepsForEver }) { engine -> aCallerWaits(engine) }
        }

    @Test
    fun theLoopSpins() =
        onAFreshRing {
            if (!asked("spins")) return@onAFreshRing
            withKernel(ScriptedKernel().apply { hang.value = Hang.WaitReturnsAtOnce }) { engine -> aCallerWaits(engine) }
        }

    @Test
    fun theCleanupBlocksTheThreadOfTheTest() =
        onAFreshRing {
            if (!asked("cleanup")) return@onAFreshRing
            val waits = CompletableDeferred<Unit>()
            val kernel =
                ScriptedKernel().apply {
                    hang.value = Hang.WaitSleepsForEver
                    onWait.value = { waits.complete(Unit) }
                }
            withKernel(kernel) { engine ->
                launch(Dispatchers.Default) { aCallerWaits(engine) }
                waits.await()
                // The loop's thread sleeps in its wait: this call waits for the loop to end, on the thread of the test.
                engine.cleanup()
            }
        }

    private suspend fun aCallerWaits(engine: IoUringEngine) {
        withEnds({ pipe(it) }) { readEnd, _ -> engine.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) } }
    }

    private fun asked(form: String): Boolean = getenv("RING_HANG_ON_PURPOSE")?.toKString() == form
}
