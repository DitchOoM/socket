package com.ditchoom.transport

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A slow step with no observer is silent (owner decision O4): nothing on stdout, however long it waits. Red before the
 * production `println` in the stall report was deleted: it printed `[stall] still waiting after 5s on …`.
 */
class StallSilenceTest {
    @Test
    @OptIn(InternalSocketApi::class)
    fun aLongWaitWithNoObserverPrintsNothing() {
        val printed = ByteArrayOutputStream()
        val before = System.out
        System.setOut(PrintStream(printed, true))
        try {
            runTest {
                reportingStall(WaitKind.Close) { delay(STALL_REPORT_AFTER * 3) }
            }
        } finally {
            System.setOut(before)
        }
        assertEquals("", printed.toString())
    }
}
