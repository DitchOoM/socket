package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Off means zero: a trace point with no trace, or with a trace that does not name its layer, builds nothing and allocates
 * 0 B (the smallest of the measured windows). On, the cost of a fact is printed per event for the cost table: bytes
 * allocated and nanoseconds, for each [WhenFull] before it is full.
 */
class RecorderAllocationTest {
    private val clock =
        object : Clock {
            private var t = 0L

            override fun now(): Nanos = Nanos(t++)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }
    private val off: Trace = Trace.Off
    private val elsewhere: Trace = Trace.of(Sessions.Everything, Recorder(1.MiB, WhenFull.DropOldest), clock)
    private val fact = Numbered(1)

    @Test
    fun noTraceAllocatesNothing() = assertEquals(0L, perEvent { off.tell(ToyLayer) { Tick(1) } })

    @Test
    fun noTraceKeepsNoNotableFactAndAllocatesNothing() = assertEquals(0L, perEvent { off.keep(fact) })

    @Test
    fun aTraceThatDoesNotNameTheLayerAllocatesNothing() = assertEquals(0L, perEvent { elsewhere.tell(ToyLayer) { Tick(1) } })

    @Test
    fun aTraceThatDoesNotCoverANotableFactAllocatesNothing() = assertEquals(0L, perEvent { elsewhere.keep(fact) })

    @Test
    fun theCostOfAFactOnIsPrinted() {
        // the shared code path is compiled before anything is timed
        val warm = Trace.of(ToyLayer, Recorder(8.MiB, WhenFull.DropOldest), clock)
        repeat(300_000) { warm.tell(ToyLayer) { Tick(1) } }
        for (name in listOf("DropOldest", "Stop", "HandOver", "DropOldest")) {
            val recorder =
                when (name) {
                    "DropOldest" -> Recorder(64.MiB, WhenFull.DropOldest)
                    "Stop" -> Recorder(64.MiB, WhenFull.Stop)
                    else -> Recorder(64.MiB, WhenFull.HandOver { })
                }
            val on = Trace.of(ToyLayer, recorder, clock)
            // before it is full: 1M entries hold every event of this loop
            val bytes = perEventWindows(on)
            val ns = nanosPerEvent(on)
            val vm = "${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}"
            val machine = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
            println("TRACE-COST $name $bytes B/event, $ns ns/event over ${AllocationWindows.WINDOWS} windows of $PER_ROUND ($vm, $machine)")
        }
    }

    private fun perEventWindows(on: Trace): Long {
        repeat(WARM_UP) { on.tell(ToyLayer) { Tick(1) } }
        return AllocationWindows.smallestOf { repeat(PER_ROUND) { on.tell(ToyLayer) { Tick(1) } } } / PER_ROUND
    }

    /** Fastest and median ns per event over [AllocationWindows.WINDOWS] windows: a kept fact is live, so some windows pay for a collection. */
    private fun nanosPerEvent(on: Trace): String {
        repeat(COMPILED) { on.tell(ToyLayer) { Tick(1) } }
        val windows = LongArray(AllocationWindows.WINDOWS)
        for (w in windows.indices) {
            val start = System.nanoTime()
            repeat(PER_ROUND) { on.tell(ToyLayer) { Tick(1) } }
            windows[w] = (System.nanoTime() - start) / PER_ROUND
        }
        windows.sort()
        return "${windows.first()} fastest, ${windows[windows.size / 2]} median"
    }

    private inline fun perEvent(crossinline body: () -> Unit): Long {
        repeat(WARM_UP) { repeat(PER_ROUND) { body() } }
        return AllocationWindows.smallestOf { repeat(PER_ROUND) { body() } } / PER_ROUND
    }

    private companion object {
        const val WARM_UP = 20_000
        const val PER_ROUND = 5_000

        /** Events before the timed windows: C2 has compiled the path (the first 40,000 run in the interpreter, C1 and C2 in turn). */
        const val COMPILED = 200_000
    }
}
