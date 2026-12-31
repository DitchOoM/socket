@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.virtualClocks
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A read of a link that keeps its own bytes measures its bound on the clock the link was given: a read that wants four bytes
 * gets two at 6 s and waits again, and what is left of its 10 s is what the virtual clock left, not the whole 10 s again.
 */
class InPlaceReadDeadlineFollowsVirtualTimeTests {
    private suspend fun TestScope.readFourBytesWhenTheRestComesAt(second: Duration): Outcome<String, Failure> {
        val link = ScriptedInPlace(onClock = testScheduler.virtualClocks().monotonic, delivery = ScriptedInPlace.Delivery.Piecemeal)
        backgroundScope.launch {
            delay(6.seconds)
            link.arrive("po")
            delay(second - 6.seconds)
            link.arrive("ng")
        }
        val input =
            object : ByteIn {
                override val readPolicy = Deadline.UntilClosed
                override val scopedReads = link
            }
        return input.read(Deadline.Within(10.seconds), atLeast = 4) { readString(4) }
    }

    @Test
    fun aReadWhoseRestComesInsideItsBudgetInVirtualTimeSucceeds() =
        runTest {
            val read = readFourBytesWhenTheRestComesAt(9.seconds)
            assertEquals("pong", read.fold({ it }, { error("failed: $it") }))
            assertEquals(9_000, testScheduler.currentTime)
        }

    @Test
    fun aReadWhoseRestComesAfterItsBudgetInVirtualTimePassesItsDeadlineAtTheBudget() =
        runTest {
            val read = readFourBytesWhenTheRestComesAt(12.seconds)
            assertIs<DeadlinePassed>(read.fold({ error("read $it at 12 s of a 10 s budget") }, { it }))
            assertEquals(10_000, testScheduler.currentTime)
        }
}
