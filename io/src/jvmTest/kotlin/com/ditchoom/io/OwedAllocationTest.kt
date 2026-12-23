package com.ditchoom.io

import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the two blocks cost beside what they replace, on the thread that starts and runs the work: [startOwed] of an [OwedWork] is a bare
 * `launch`, one of two blocks at most one step of the heap (16 B) more, and a [TakeOnce] is itself and its word. `jvmAllocationC1Test` runs the
 * same with C2 off.
 */
class OwedAllocationTest {
    private class OneTask : CoroutineDispatcher() {
        private var task: Runnable = Runnable { }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            task = block
        }

        fun turn() = task.run()
    }

    private class Conn : OwedWork {
        var runs = 0
        var ends = 0

        override suspend fun work() {
            runs++
        }

        override fun onEnd(how: WorkEnd) {
            ends++
        }
    }

    private val lane = OneTask()
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private var kept: Any = Unit

    private inline fun bytesOf(crossinline round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        return AllocationWindows.smallestOn(id, WINDOWS) { repeat(ROUNDS) { round() } } / ROUNDS
    }

    @Test
    fun aStartCostsWhatALaunchWithAFinallyDoes() {
        val conn = Conn()
        val launched =
            bytesOf {
                scope.launch {
                    try {
                        conn.work()
                    } finally {
                        conn.onEnd(WorkEnd.Returned)
                    }
                }
                lane.turn()
            }
        val ofAnObject =
            bytesOf {
                scope.startOwed(conn)
                lane.turn()
            }
        val ofTwoBlocks =
            bytesOf {
                scope.startOwed(begins = Begins.WhileActive, work = { conn.work() }) { conn.onEnd(it) }
                lane.turn()
            }
        assertEquals(launched, ofAnObject, "an object that is both blocks")
        assertEquals(launched + HEAP_STEP, ofTwoBlocks, "two blocks")
        assertEquals(conn.runs, conn.ends)
    }

    /** What each accepted connection costs its listener. */
    @Test
    fun aStartThatHoldsSomething() {
        val conn = Conn()
        val bytes =
            bytesOf {
                val once = takeOnce(conn) { it.work() }
                scope.startOwed(once, begins = Begins.Always, work = { conn.work() }) { conn.onEnd(it) }
                lane.turn()
            }
        assertTrue(bytes <= HOLDING, "$bytes B")
    }

    /** What it costs where nothing goes wrong. */
    @Test
    fun aThingHeldUntilItIsReturned() {
        val conn = Conn()
        val bare = bytesOf { scope.launch(start = CoroutineStart.UNDISPATCHED) { kept = conn } }
        val held =
            bytesOf {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    kept = heldUntilReturned<Conn, Conn>({ it.work() }) { hold -> conn.also { hold(it) } }
                }
            }
        assertTrue(held - bare <= HELD, "${held - bare} B")
    }

    @Test
    fun aHandOverIsOneObjectAndItsWord() {
        val conn = Conn()
        val bytes =
            bytesOf {
                val once = takeOnce(conn) { it.work() }
                once.take({ it.onEnd(WorkEnd.Returned) }, { }, { })
                kept = once
            }
        assertEquals(2 * HEAP_STEP, bytes)
    }

    private companion object {
        const val WARM_UP = 50_000
        const val WINDOWS = 10
        const val ROUNDS = 1_000
        const val HEAP_STEP = 16L

        /** The holder and its place in the caller's frame, with C2 off. */
        const val HELD = 32L

        /** On arm64; C2 on x64 leaves 472. */
        const val HOLDING = 552L
    }
}
