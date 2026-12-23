@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A connect's deadline is one moment of its clock. A clock that passes it right after any of the reads a wait makes ends that
 * wait; a wait that counted what was left from a read of its own would move past the jump and never end.
 */
@OptIn(ExperimentalAtomicApi::class)
class ConnectDeadlineIsOneMomentTests {
    /** Jumps by [by] right after its read number [read], and stands still before and after. */
    private class JumpingClock(
        private val read: Int,
        private val by: Duration,
    ) : Clock {
        private val reads = AtomicInt(0)

        override fun now(): Nanos = Nanos(if (reads.incrementAndFetch() > read) by.inWholeNanoseconds else 0L)

        override suspend fun sleepUntil(time: Nanos) {
            while (now().raw < time.raw) yield()
        }
    }

    @Test
    fun aClockThatPassesTheDeadlineBetweenTwoReadsStillEndsTheWait() =
        recordedBlocking {
            for (read in 1..4) {
                val deadline = ConnectDeadline.after(BOUND, Clocks(JumpingClock(read, BOUND), Clocks.System.wall))
                val kept =
                    withTimeoutOrNull(HANG) {
                        keptWithin(deadline.until, { it: String -> Unit }) { awaitCancellation() }
                    }
                assertSame<Any?>(Kept.Late, kept, "the clock passed the deadline after read $read and the wait never ended")
            }
        }

    private companion object {
        val BOUND = 10.seconds
        val HANG = 5.seconds
    }
}
