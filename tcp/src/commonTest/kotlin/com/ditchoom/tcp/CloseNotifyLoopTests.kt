@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The loop that sends our close_notify through a TLS library's shutdown call, over scripted turns and a held clock: what the
 * library says (wait to write, wait to read, sent) and when the clock moves are the test's, so no socket's buffer decides.
 */
class CloseNotifyLoopTests {
    private val clock = HandClock()

    /** The one moment of each test's alert, five seconds from its start. */
    private val until = Clocks(clock, Clocks.System.wall).marks.markNow() + 5.seconds

    private class Script(
        private val turns: List<ShutdownStep>,
    ) {
        var calls = 0
        val waited = ArrayList<Pair<ShutdownStep, Duration>>()

        suspend fun step(): ShutdownStep = turns[calls++]
    }

    @Test
    fun everyWaitTheLibraryAsksForIsTakenBeforeItIsCalledAgain() =
        runTest {
            val script = Script(listOf(ShutdownStep.WaitToWrite, ShutdownStep.WaitToRead, ShutdownStep.WaitToWrite, ShutdownStep.Sent))
            val outcome =
                sendCloseNotifyWithin(script::step, until::hasPassedNow) { step ->
                    script.waited += step to -until.elapsedNow()
                    false
                }
            assertEquals(AlertOutcome.Sent, outcome)
            assertEquals(4, script.calls)
            assertEquals(
                listOf(ShutdownStep.WaitToWrite, ShutdownStep.WaitToRead, ShutdownStep.WaitToWrite),
                script.waited.map { it.first },
            )
        }

    @Test
    fun aWaitThatRunsOutGivesUpAndTheLibraryIsNotCalledAgain() =
        runTest {
            val script = Script(listOf(ShutdownStep.WaitToWrite, ShutdownStep.Sent))
            val outcome = sendCloseNotifyWithin(script::step, until::hasPassedNow) { true }
            assertEquals(AlertOutcome.GaveUp, outcome)
            assertEquals(1, script.calls)
        }

    @Test
    fun eachWaitGetsWhatIsLeftOfTheOneLimitNotAFreshCopyOfIt() =
        runTest {
            val script = Script(listOf(ShutdownStep.WaitToWrite, ShutdownStep.WaitToWrite, ShutdownStep.Sent))
            sendCloseNotifyWithin(script::step, until::hasPassedNow) { step ->
                script.waited += step to -until.elapsedNow()
                clock.advance(2.seconds)
                false
            }
            assertEquals(listOf(5.seconds, 3.seconds), script.waited.map { it.second })
        }

    @Test
    fun aLimitThatPassedDuringTheCallEndsTheLoopWithoutAnotherWait() =
        runTest {
            var waits = 0
            val outcome =
                sendCloseNotifyWithin(
                    step = {
                        clock.advance(6.seconds)
                        ShutdownStep.WaitToWrite
                    },
                    passed = until::hasPassedNow,
                    wait = {
                        waits++
                        false
                    },
                )
            assertEquals(AlertOutcome.GaveUp, outcome)
            assertEquals(0, waits)
        }

    @Test
    fun aCancellationIsTheCallersAndAFailureOfTheLibraryEndsTheLoop() =
        runTest {
            assertFailsWith<CancellationException> {
                sendCloseNotifyWithin({ ShutdownStep.WaitToWrite }, until::hasPassedNow) { throw CancellationException("cancelled") }
            }
            assertFailsWith<IllegalStateException> {
                sendCloseNotifyWithin({ throw IllegalStateException("shutdown failed") }, until::hasPassedNow) { false }
            }
        }
}
