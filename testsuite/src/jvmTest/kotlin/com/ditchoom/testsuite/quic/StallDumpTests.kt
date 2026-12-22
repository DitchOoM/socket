package com.ditchoom.testsuite.quic

import com.ditchoom.testkit.flight.RecordedFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

class StallDumpTests {
    /**
     * A test that times out while a thread is blocked must say where: the dump is printed before the
     * deadline cancels anything, and names the blocking call. Without it the failure names only the
     * timer that fired.
     */
    @Test
    fun aRunQuicTestThatTimesOutNamesTheCallItWasBlockedIn() {
        val printed =
            capturingStdout {
                val failure =
                    assertFailsWith<RecordedFailure>("the blocked call must outlast runQuicTest's deadline") {
                        runQuicTest(timeout = DEADLINE) {
                            withContext(Dispatchers.IO) { blockedPastTheDeadline() }
                        }
                    }
                assertIs<TimeoutCancellationException>(failure.cause)
            }
        assertTrue("STALL-DUMP runQuicTest deadline" in printed, "no stall dump was printed:\n$printed")
        assertTrue("blockedPastTheDeadline" in printed, "the dump does not name the blocking call:\n$printed")
    }

    /** No clock: a dump that is due in an hour is pending in the timer until it is disarmed, and gone from it then, so it never comes due. */
    @Test
    fun aDumpDisarmedBeforeItIsDueLeavesTheTimerAndSoPrintsNothing() {
        val pendingBefore = StallDumpTimer.queue.size
        val dump = armStallDump(1.hours, "disarmed")
        assertEquals(pendingBefore + 1, StallDumpTimer.queue.size, "the armed dump is pending in the timer")
        dump.disarm()
        assertEquals(pendingBefore, StallDumpTimer.queue.size, "a disarmed dump is gone from the timer")
    }

    // runQuicTest scales its deadline by QUIC_TEST_TIME_SCALE (3 on CI), so the block must outlast
    // the scaled deadline, not the nominal one.
    private fun blockedPastTheDeadline() = Thread.sleep((DEADLINE.scaled + 500.milliseconds).inWholeMilliseconds)

    private companion object {
        val DEADLINE = 500.milliseconds
    }

    private fun capturingStdout(block: () -> Unit): String {
        val original = System.out
        val captured = ByteArrayOutputStream()
        System.setOut(PrintStream(captured, true))
        try {
            block()
        } finally {
            System.setOut(original)
        }
        return captured.toString()
    }
}
