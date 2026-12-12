@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.DescriptorCeiling
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorLimits
import com.ditchoom.io.DescriptorRaise
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readDescriptorCeiling
import com.ditchoom.io.readDescriptorLimit
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.DescriptorLimitLow
import com.ditchoom.transport.DescriptorLimitPolicy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LOW_DESCRIPTOR_LIMIT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A server's first bind raises the process's soft descriptor limit to the hard one, once; an embedder that opts out keeps
 * its limit and is told it is low. Each test starts from a limit it lowers itself ([atDescriptorLimit], which puts the
 * runner's own back), and a [DescriptorBudget] of its own, so the process's one raise is seen again.
 */
class DescriptorRaiseNativeTests {
    private class Seen {
        val events = mutableListOf<Observed>()
        val watch = Watch.On(ObserverLane(Observer { events += it }, DrainStart { it.drain() }))
    }

    private val at = Where.Server(7000)

    private fun soft(): Long = assertIs<DescriptorLimit.Soft>(readDescriptorLimit()).descriptors

    @Test
    fun aFirstBindRaisesTheSoftLimitToTheHardLimit_andNeverAgain() =
        runTestNoTimeSkipping {
            atDescriptorLimit(spare = SPARE) { low ->
                val budget = DescriptorBudget()
                assertEquals(low, soft())
                budget.onServerBind(DescriptorLimitPolicy.RaiseToHard, Watch.Off, at)
                val raised = soft()
                val hard = readDescriptorCeiling()
                assertTrue(raised > low, "the bind left the soft limit at $low")
                if (hard is DescriptorCeiling.Bounded) assertTrue(raised <= hard.descriptors, "raised to $raised past the hard limit $hard")
                // Lowered again, the same budget does not raise a second time: once per process.
                atDescriptorLimit(spare = SPARE) { lowAgain ->
                    budget.onServerBind(DescriptorLimitPolicy.RaiseToHard, Watch.Off, at)
                    assertEquals(lowAgain, soft())
                }
            }
        }

    @Test
    fun anEmbedderThatOptsOut_keepsItsLimit_andIsToldItIsLowWithTheHardLimitAndWhatWasDeclined() =
        runTestNoTimeSkipping {
            atDescriptorLimit(spare = SPARE) { low ->
                val seen = Seen()
                val budget = DescriptorBudget()
                budget.onServerBind(DescriptorLimitPolicy.LeaveAsIs, seen.watch, at)
                assertEquals(low, soft(), "an opted-out bind changed the limit")
                val told = assertIs<DescriptorLimitLow>(seen.events.single())
                assertEquals(DescriptorLimits(DescriptorLimit.Soft(low), readDescriptorCeiling()), told.limits)
                assertEquals(DescriptorRaise.Declined, told.raise)
                assertEquals(LOW_DESCRIPTOR_LIMIT, told.threshold)
                assertEquals(at, told.at)
                // Opting out left the budget's raise unused: the next bind, not opted out, raises.
                budget.onServerBind(DescriptorLimitPolicy.RaiseToHard, Watch.Off, at)
                assertTrue(soft() > low)
            }
        }

    @Test
    fun aRaiseIsReportedWithWhereItCameFromAndWhereItWent() =
        runTestNoTimeSkipping {
            atDescriptorLimit(spare = SPARE) { low ->
                val seen = Seen()
                // A limit raised to somewhere still low (a hard limit under the threshold) is told as low, with the raise.
                DescriptorBudget().onServerBind(DescriptorLimitPolicy.RaiseToHard, seen.watch, at)
                val now = soft()
                val raise =
                    seen.events
                        .filterIsInstance<DescriptorLimitLow>()
                        .singleOrNull()
                        ?.raise
                if (now < LOW_DESCRIPTOR_LIMIT) {
                    assertEquals(DescriptorRaise.Raised(low, now), raise)
                } else {
                    assertEquals(null, raise, "a limit of $now is not low")
                }
            }
        }

    private companion object {
        const val SPARE = 64
    }
}
