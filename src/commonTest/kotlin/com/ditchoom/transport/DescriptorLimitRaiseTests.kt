@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.io.DescriptorCeiling
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorLimits
import com.ditchoom.io.DescriptorRaise
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readDescriptorLimit
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The soft limit a server bind raises to, and the warning it tells when what is left is low. */
class DescriptorLimitRaiseTests {
    private class Seen {
        val events = mutableListOf<Observed>()
        val watch = Watch.of(Observer { events += it }, DrainStart { it.drain() }) as Watch.On
    }

    private val at = Where.Server(7000)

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
        assertTrue("threshold=$LOW_DESCRIPTOR_LIMIT" in told.toString() && "AtCeiling" in told.toString(), "$told")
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
    fun aBindOptedOut_isToldItsLimitWasDeclined_wheneverTheLimitIsLow() =
        runTest {
            val seen = Seen()
            DescriptorBudget().onServerBind(DescriptorLimitPolicy.LeaveAsIs, seen.watch, at)
            val soft = readDescriptorLimit()
            val low = soft is DescriptorLimit.Soft && soft.descriptors < LOW_DESCRIPTOR_LIMIT
            assertEquals(low, seen.events.isNotEmpty(), "limit $soft")
            seen.events.forEach { assertEquals(DescriptorRaise.Declined, assertIs<DescriptorLimitLow>(it).raise) }
        }

    /**
     * The first report of a budget runs on another dispatcher, here the test's: it runs nothing until the test waits, so the caller is
     * cancelled before the report was made. It still goes on after the call, holding the server it bound.
     */
    @Test
    fun aCallerCancelledDuringTheFirstReport_goesOnWithItsServer() =
        runTest {
            val report = StandardTestDispatcher(testScheduler)
            var wentOn = false
            val bind =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    DescriptorBudget(report).onServerBind(DescriptorLimitPolicy.LeaveAsIs, Watch.Off, at)
                    wentOn = true
                }
            assertFalse(wentOn, "the first report has not run yet")
            bind.cancel()
            bind.join()
            assertTrue(wentOn, "the cancellation was raised between the bind and its caller")
        }
}
