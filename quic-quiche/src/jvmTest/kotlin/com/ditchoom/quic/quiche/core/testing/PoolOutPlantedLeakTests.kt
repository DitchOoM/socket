package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import org.junit.Assume.assumeTrue
import kotlin.test.Test

/**
 * The proof that [PoolOutListener] fails a leak. With `-PpoolOutPlant` this class takes one more than [PoolOutListener.CLASS_LIMIT]
 * runs of the I/O pool and keeps them, and the run of `:quic-quiche:jvmTest` fails naming this class and the count. With
 * `-PpoolOutPlant=3` it keeps three: under the class limit, so only the end-of-run check ([EndOfRun]) fails the run, saying how many
 * runs it ended with above the resident ones. Without the flag the test is skipped, so the suite is green.
 */
class PoolOutPlantedLeakTests {
    @Test
    fun aPlantedLeakFailsTheRunByTheNameOfItsClass() {
        assumeTrue("planted only with -PpoolOutPlant", System.getProperty("quiche.poolOut.plant") == "true")
        // `-PpoolOutPlant=<n>` plants n runs: a few, under the class limit, are what only the end-of-run check ([EndOfRun]) catches.
        val runs = System.getProperty("quiche.poolOut.plant.runs")?.toIntOrNull() ?: (PoolOutListener.CLASS_LIMIT + 1)
        kept = List(runs) { BufferPool.io.allocate(64.bytes) }
    }

    private companion object {
        /** Held where nothing frees it. */
        @Suppress("unused")
        var kept: Any? = null
    }
}
