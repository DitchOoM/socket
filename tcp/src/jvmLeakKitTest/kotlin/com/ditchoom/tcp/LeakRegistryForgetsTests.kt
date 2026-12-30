package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.LeakRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TestTimeSource

/**
 * The leak kit gives a test's factories back when the test is settled. Each remembers up to a thousand buffers it made, with a
 * stack for each: kept for the life of the process, 6,500 of them filled the 512 MB heap of a quic-quiche test process.
 */
class LeakRegistryForgetsTests {
    @Test
    fun aSettledTestsFactoriesAreForgottenAndAnotherTestsAreKept() {
        val ended = "LeakRegistryForgetsTests/ended"
        val other = "LeakRegistryForgetsTests/other"
        val running = LeakRegistry.scope
        val held =
            try {
                LeakRegistry.scope = ended
                LeakRegistry
                    .open("tcp", BufferFactory.Default)
                    .factory
                    .allocate(16.bytes)
                    .freeNativeMemory()
                val held = LeakRegistry.open("tcp", BufferFactory.Default).factory.allocate(16.bytes)
                LeakRegistry.scope = other
                LeakRegistry.open("tcp", BufferFactory.Default)
                held
            } finally {
                LeakRegistry.scope = running
            }
        try {
            runBlocking { LeakRegistry.settle(ended, TestTimeSource().markNow()) }
            assertEquals(0, LeakRegistry.entriesOf(ended).size, "factories of the settled test still kept")
            assertEquals(1, LeakRegistry.entriesOf(other).size, "factories of the test that was not settled")
        } finally {
            held.freeNativeMemory()
            runBlocking { LeakRegistry.settle(other, TestTimeSource().markNow()) }
        }
    }

    @Test
    fun aThousandCleanTestsLeaveNothingInTheRegistry() {
        val running = LeakRegistry.scope
        val before = LeakRegistry.kept
        val sizes =
            (1..CLEAN_TESTS).map { n ->
                val scope = "LeakRegistryForgetsTests/clean-$n"
                try {
                    LeakRegistry.scope = scope
                    LeakRegistry
                        .open("tcp", BufferFactory.Default)
                        .factory
                        .allocate(16.bytes)
                        .freeNativeMemory()
                } finally {
                    LeakRegistry.scope = running
                }
                val settled = runBlocking { LeakRegistry.settle(scope, TestTimeSource().markNow()) }
                assertEquals(1, settled.checked, "factories checked for $scope")
                assertEquals(0, settled.stillOut, "runs out after $scope")
                LeakRegistry.kept
            }
        assertEquals(setOf(before), sizes.toSet(), "factories the registry keeps after each clean test")
    }

    private companion object {
        const val CLEAN_TESTS = 1_000
    }
}
