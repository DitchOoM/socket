@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.FailingRead
import com.ditchoom.io.datagram.FailingReads
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/** The pause of a receiver whose reads fail, on a clock that the test holds. */
class FailedReadsPauseTests {
    private val failure =
        DatagramRefusal.NotNow.ReadFailed(
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(95),
        )
    private val clock = LinkTestClock()
    private val clocks = Clocks(clock, Clocks.System.wall)

    // The wake runs where the test moves the clock, so nothing here waits for another thread.
    private val reads = FailedReads(clocks, PauseTimer(clocks.monotonic, Dispatchers.Unconfined))

    @Test
    fun thePauseGrowsWithEachFailureAndADatagramMakesItShortAgain() =
        runTest {
            for (pause in listOf(10, 20, 40, 80, 160, 320, 640, 1000, 1000)) restsFor(pause.milliseconds)
            reads.took()
            restsFor(10.milliseconds)
        }

    /** An error that comes once in a long while is met with the shortest pause, not with the one the last run of errors had grown to. */
    @Test
    fun aFailureAfterAQuietTimeStartsThePausesAgain() =
        runTest {
            for (pause in listOf(10, 20, 40)) restsFor(pause.milliseconds)
            // The reads since then worked or found nothing: more than twice the last pause went by without a failure.
            clock.advance(81.milliseconds)
            restsFor(10.milliseconds)
            restsFor(20.milliseconds)
        }

    @Test
    fun aCloseEndsThePauseAtOnce() =
        runTest {
            val resting = launch(start = CoroutineStart.UNDISPATCHED) { reads.rest(failure) }
            runCurrent()
            assertFalse(resting.isCompleted)
            reads.close()
            runCurrent()
            assertTrue(resting.isCompleted, "the clock did not move")
        }

    /** The receiver says nothing of a socket whose reads go on failing, so the process's listener is told, once. */
    @Test
    fun readsThatGoOnFailingAreToldOnce() =
        runTest {
            val told = mutableListOf<FailingRead>()
            val before = FailingReads.listen { if (it.why === failure) told += it }
            try {
                for (pause in listOf(10, 20, 40, 80, 160, 320, 640)) restsFor(pause.milliseconds)
                assertEquals(0, told.size, "a failure that may pass is nobody's news")
                repeat(3) { restsFor(1000.milliseconds) }
                assertEquals(listOf(8), told.map { it.failures })
            } finally {
                FailingReads.listen(before)
            }
        }

    /** One rest: over at [pause], and not a nanosecond before. */
    private fun TestScope.restsFor(pause: Duration) {
        val resting = launch(start = CoroutineStart.UNDISPATCHED) { reads.rest(failure) }
        runCurrent()
        clock.advance(pause - 1.nanoseconds)
        runCurrent()
        assertFalse(resting.isCompleted, "still resting just before $pause")
        clock.advance(1.nanoseconds)
        runCurrent()
        assertTrue(resting.isCompleted, "over at $pause")
    }
}
