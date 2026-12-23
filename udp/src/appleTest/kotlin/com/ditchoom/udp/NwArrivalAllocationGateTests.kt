@file:OptIn(NativeRuntimeApi::class, kotlin.ExperimentalStdlibApi::class)

package com.ditchoom.udp

import platform.Foundation.NSData
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration

/**
 * What a datagram that arrives on a Network.framework link costs in Kotlin objects, counted by the collector (the objects it swept after the
 * run, with no collection during it): the ring is a block made once, and an arrival fills a slot in. A value made for each datagram, or for
 * its result, is [CYCLES] objects here; the few that the runtime's own threads make meanwhile are under [NOISE].
 */
class NwArrivalAllocationGateTests {
    @Test
    fun aDatagramThatArrivesAndIsTakenMakesNoObjectOfItsOwn() {
        val ring = NwArrivalRing(64)
        val content = NSData()
        val allocated =
            allocatedDuring {
                var heard = 0
                repeat(CYCLES / 32) {
                    repeat(32) { ring.addDatagram(content) }
                    while (ring.peek() == NwArrivalKind.Datagram) {
                        if (ring.content() === content) heard++
                        ring.pop()
                    }
                }
                check(heard == CYCLES / 32 * 32)
                ring.addEnded()
                check(ring.peek() == NwArrivalKind.Ended)
                ring.pop()
            }
        println("NW arrival ring: $allocated bytes of Kotlin objects for $CYCLES datagrams")
        assertTrue(allocated < NOISE_BYTES, "$allocated bytes of Kotlin objects for $CYCLES datagrams: the ring makes a value for each")
    }

    /**
     * The bytes of Kotlin objects made while [block] ran, as the collector counts them: the heap it saw before its second run, less what was alive
     * after its first. The collector does not run in between (its trigger is raised out of reach), and runs to its end each time.
     */
    private fun allocatedDuring(block: () -> Unit): Long {
        // The collector's settings are the whole test run's: put back what was found, or the tests after this one see a collector that never rests.
        val autotune = GC.autotune
        val target = GC.targetHeapBytes
        val interval = GC.regularGCInterval
        try {
            GC.autotune = false
            GC.targetHeapBytes = 1L shl 30
            GC.regularGCInterval = Duration.INFINITE
            // A run sweeps while the program goes on, and what it reports as alive afterwards may still hold what it is sweeping: the second
            // run starts after the first one's sweep, so what it left alive is the baseline.
            GC.collect()
            GC.collect()
            val alive = heapAfter(GC.lastGCInfo ?: fail("the collector told nothing of its run"))
            block()
            GC.collect()
            return heapBefore(GC.lastGCInfo ?: fail("the collector told nothing of its last run")) - alive
        } finally {
            GC.regularGCInterval = interval
            GC.targetHeapBytes = target
            GC.autotune = autotune
        }
    }

    private fun heapAfter(info: kotlin.native.runtime.GCInfo): Long = info.memoryUsageAfter.values.sumOf { it.totalObjectsSizeBytes }

    private fun heapBefore(info: kotlin.native.runtime.GCInfo): Long = info.memoryUsageBefore.values.sumOf { it.totalObjectsSizeBytes }

    private companion object {
        const val CYCLES = 100_000
        const val NOISE_BYTES = 64_000L
    }
}
