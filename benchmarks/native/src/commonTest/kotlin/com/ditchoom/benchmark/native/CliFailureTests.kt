package com.ditchoom.benchmark.native

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A benchmark that cannot be set up (a peer refused it, the process has no descriptor left: `ulimit -n 256` over ssh on a Mac)
 * is a failure the driver reads, not an uncaught exception, which aborts a Kotlin/Native process. The ones already opened
 * are released.
 */
class CliFailureTests {
    @Test
    fun aSetUpThatFailsStillTearsDown() =
        runTest {
            val bench = Refusing()
            val thrown = runCatching { runBench(bench, Config("none"), NoPlatform, 0, 1, 1, false) }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException, "$thrown")
            assertTrue(bench.tornDown, "the connections a failed set-up opened were left open")
        }

    @Test
    fun aBenchmarkThatCannotSetUpIsAFailureResultNotAnUncaughtException() =
        runTest {
            FAILING = Refusing()
            val ok = runCli(arrayOf("--bench", "refusing", "--cert-dir", "none"), NoPlatform, listOf { FAILING })
            assertFalse(ok)
            assertEquals(true, FAILING.tornDown)
        }

    private class Refusing : Bench("refusing", Kind.Latency) {
        var tornDown = false

        override suspend fun setUp(config: Config) = throw IllegalStateException("peer did not connect: DescriptorsExhausted")

        override suspend fun op() = Unit

        override suspend fun tearDown() {
            tornDown = true
        }
    }

    private object NoPlatform : Platform {
        override val target = "test"
        override val isDebug = false

        override fun cpuSeconds() = 0.0

        override fun collectionCount() = 0L

        override fun heapBytesAfterLastCollection() = 0L

        override suspend fun countAllocation(
            ops: Int,
            rounds: Int,
            op: suspend () -> Unit,
        ): Allocation? = null
    }

    private companion object {
        lateinit var FAILING: Refusing
    }
}
