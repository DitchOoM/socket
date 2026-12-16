package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import org.junit.Assume.assumeTrue
import kotlin.test.Test

/**
 * The proof that [PoolOutListener] fails a class that leaves a run of the I/O pool out: with `-PpoolOutPlant` this class takes
 * one run and keeps it, and the run of `:quic-quiche:jvmTest` fails naming this class and the count. Without the flag the test
 * is skipped, so the suite is green.
 */
class PoolOutPlantedLeakTests {
    @Test
    fun aPlantedLeakFailsTheRunByTheNameOfItsClass() {
        assumeTrue("planted only with -PpoolOutPlant", System.getProperty("quiche.poolOut.plant") == "true")
        kept = BufferPool.io.allocate(64.bytes)
    }

    private companion object {
        /** Held where nothing frees it. */
        @Suppress("unused")
        var kept: Any? = null
    }
}
