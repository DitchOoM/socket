@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/** As `OwedAllocationTest` on the JVM, in objects: a start makes no more of them than a `launch` with a `finally`, a hand-over two. */
class OwedNativeAllocationTests {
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

    @Test
    fun aStartMakesNoMoreObjectsThanALaunch_andAHandOverMakesTwo() {
        val conn = Conn()
        val launched =
            objectsPerRound {
                scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        conn.work()
                    } finally {
                        conn.onEnd(WorkEnd.Returned)
                    }
                }
                lane.turn()
            }
        val ofAnObject =
            objectsPerRound {
                scope.startOwed(conn)
                lane.turn()
            }
        val ofTwoBlocks =
            objectsPerRound {
                scope.startOwed(begins = Begins.WhileActive, work = { conn.work() }) { conn.onEnd(it) }
                lane.turn()
            }
        val handOver =
            objectsPerRound {
                val once = takeOnce(conn) { it.work() }
                once.take({ it.onEnd(WorkEnd.Returned) }, { }, { })
                kept = once
            }
        println(
            "[owed] objects: launch $launched, an object that is both blocks $ofAnObject, two blocks $ofTwoBlocks, a hand-over $handOver",
        )
        assertTrue(launched > 0)
        assertTrue(ofAnObject <= launched, "an object that is both blocks: $ofAnObject, a launch: $launched")
        assertTrue(ofTwoBlocks <= launched, "two blocks: $ofTwoBlocks, a launch: $launched")
        assertEquals(2L, handOver)
    }

    /** Objects made per round, counted by the collector's own sweeps: least of a few windows, so other threads' do not count. */
    private inline fun objectsPerRound(round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        GC.regularGCInterval = Duration.INFINITE
        GC.minHeapBytes = Long.MAX_VALUE
        try {
            var fewest = Long.MAX_VALUE
            repeat(WINDOWS) {
                GC.collect()
                val kept =
                    GC.lastGCInfo!!
                        .sweepStatistics.values
                        .sumOf { it.keptCount }
                repeat(ROUNDS) { round() }
                GC.collect()
                val found =
                    GC.lastGCInfo!!
                        .sweepStatistics.values
                        .sumOf { it.keptCount + it.sweptCount }
                fewest = minOf(fewest, (found - kept) / ROUNDS)
            }
            return fewest
        } finally {
            GC.regularGCInterval = interval
            GC.minHeapBytes = least
        }
    }

    private companion object {
        const val WARM_UP = 100
        const val WINDOWS = 3
        const val ROUNDS = 10_000
    }
}
