@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The soft limit a server bind raises to, and the warning it tells when what is left is low. */
class DescriptorLimitRaiseTests {
    private class Seen {
        val events = mutableListOf<Observed>()
        val watch = Watch.On(ObserverLane(Observer { events += it }, DrainStart { it.drain() }))
    }

    private val at = Where.Server(7000)

    @Test
    fun theSoftLimitRisesToTheHardLimit_orToTheCapWhereTheHardLimitIsHigherOrUnlimited() {
        assertEquals(1_048_576L, raisedSoftLimit(1024, DescriptorCeiling.Bounded(1_048_576), cap = 2_000_000))
        assertEquals(10_240L, raisedSoftLimit(256, DescriptorCeiling.Bounded(1_048_576), cap = 10_240))
        assertEquals(10_240L, raisedSoftLimit(256, DescriptorCeiling.Unlimited, cap = 10_240))
    }

    @Test
    fun theSoftLimitIsNeverLowered_andAnUnreadableHardLimitRaisesNothing() {
        assertNull(raisedSoftLimit(65_536, DescriptorCeiling.Bounded(65_536), cap = 1_000_000))
        assertNull(raisedSoftLimit(65_536, DescriptorCeiling.Bounded(4096), cap = 1_000_000))
        assertNull(raisedSoftLimit(20_000, DescriptorCeiling.Unlimited, cap = 10_240))
        assertNull(raisedSoftLimit(256, DescriptorCeiling.Unreadable, cap = 10_240))
    }

    @Test
    fun aLimitBelowTheThreshold_isToldWithTheLimitsTheRaiseAndTheThreshold() {
        val seen = Seen()
        val hard = DescriptorCeiling.Bounded(2048)
        warnIfLow(DescriptorLimit.Soft(1024), { hard }, DescriptorRaise.AtCeiling(1024), seen.watch, at)
        val told = assertIs<DescriptorLimitLow>(seen.events.single())
        assertEquals(DescriptorLimits(DescriptorLimit.Soft(1024), hard), told.limits)
        assertEquals(DescriptorRaise.AtCeiling(1024), told.raise)
        assertEquals(LOW_DESCRIPTOR_LIMIT, told.threshold)
        assertEquals(at, told.at)
        assertEquals(Level.Warning, told.level)
        assertTrue("ulimit -n" in told.toString() && "LimitNOFILE" in told.toString() && "launchctl" in told.toString(), "$told")
    }

    @Test
    fun aLimitAtTheThresholdOrAboveItOrUnreadable_isNotToldAndTheHardLimitIsNotRead() {
        val seen = Seen()
        for (soft in listOf(DescriptorLimit.Soft(LOW_DESCRIPTOR_LIMIT), DescriptorLimit.Soft(1_048_576), DescriptorLimit.Unreadable)) {
            warnIfLow(soft, { error("read the hard limit for $soft") }, DescriptorRaise.NotOurs, seen.watch, at)
        }
        assertEquals(emptyList(), seen.events)
        warnIfLow(DescriptorLimit.Soft(1), { error("no watcher: nothing is built") }, DescriptorRaise.NotOurs, Watch.Off, at)
    }

    @Test
    fun theConfigRaisesByDefault_andAnEmbedderOptsOutWithOneCall() {
        assertEquals(DescriptorLimitPolicy.RaiseToHard, TransportConfig.Default.descriptorLimit)
        val leave = TransportConfig.Default.withDescriptorLimit(DescriptorLimitPolicy.LeaveAsIs)
        assertEquals(DescriptorLimitPolicy.LeaveAsIs, leave.descriptorLimit)
        assertFalse(leave == TransportConfig.Default)
    }

    @Test
    fun aBindOptedOut_isToldItsLimitWasDeclined_wheneverTheLimitIsLow() {
        val seen = Seen()
        DescriptorBudget().onServerBind(DescriptorLimitPolicy.LeaveAsIs, seen.watch, at)
        val soft = readDescriptorLimit()
        val low = soft is DescriptorLimit.Soft && soft.descriptors < LOW_DESCRIPTOR_LIMIT
        assertEquals(low, seen.events.isNotEmpty(), "limit $soft")
        seen.events.forEach { assertEquals(DescriptorRaise.Declined, assertIs<DescriptorLimitLow>(it).raise) }
    }
}
