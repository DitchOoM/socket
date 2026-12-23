@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * What the bound of an open is counted on: the clocks it was given, so a bound of ten seconds passes when the test's clock
 * is moved ten seconds, with no real time passing, and the open that never returned is cancelled. A bound counted on the
 * machine's clock instead arms nothing on the test's clock and would wait out the ten real seconds, so the test's own hang
 * guard ends it red.
 */
class KeptWithinOnTheClockTests {
    @Test
    fun aBoundThatPassesOnTheGivenClockEndsTheOpenWithNoRealTime() =
        recordedBlocking {
            val clock = HandClock()
            val opening = CompletableDeferred<Unit>()
            val kept =
                async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    keptWithin(Until.after(BOUND, clock.clocks()), { it: String -> Unit }) {
                        opening.complete(Unit)
                        awaitCancellation()
                    }
                }
            withTimeout(HANG) {
                opening.await()
                // The bound is armed on the clock before the time moves: a sleeper waits for it.
                while (clock.sleeping() == 0) yield()
                clock.advance(BOUND)
                assertSame(Kept.Late, kept.await(), "the bound passed on the clock before anything was opened")
            }
            assertEquals(0, clock.sleeping(), "the bound's wait was let go once it passed")
        }

    private companion object {
        val BOUND = 10.seconds
        val HANG = 20.seconds
    }
}
