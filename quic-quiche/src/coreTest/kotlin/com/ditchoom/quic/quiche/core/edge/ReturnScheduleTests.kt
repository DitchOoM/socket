package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.testing.testPinHandle
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The return schedule on its own, on a clock the test sets: what each wake does, and what a stale one does not. */
class ReturnScheduleTests {
    private var clock = 0L
    private val timer =
        object : FeedTimer {
            override fun now(): Nanos = Nanos(clock)

            override fun sleepless(): Nanos = now()

            override suspend fun until(at: Nanos) = Unit
        }
    private val wifiUp = NetworkState.Routable(STANDBY_WIFI, InternetAccess.Observed.Confirmed)
    private val onStandby =
        Carried(SocketTicket(2), ANY_V4, STANDBY_CELLULAR, SocketPin.Network(STANDBY_CELLULAR, testPinHandle()))
    private val onDefault = Carried(SocketTicket(3), ANY_V4, STANDBY_WIFI)

    /** A wake set by a state that no longer stands asks nothing and changes nothing. */
    @Test
    fun aStaleWakeIsANoOp() {
        val schedule = ReturnSchedule(timer)
        schedule.reconcile(wifiUp, onStandby)
        val first = assertIs<StandbyReturn.Parked>(schedule.now())
        assertEquals(Due.Ask, schedule.due(first))
        val second = schedule.now()
        assertEquals(Due.Stale, schedule.due(first), "a wake of the schedule it replaced asked again")
        assertSame(second, schedule.now(), "a stale wake changed the schedule")
    }

    /** A return's hold-down ends at its wake: the next move onto the standby link starts the schedule at its first wait. */
    @Test
    fun aHoldDownsEndLeavesTheScheduleIdle() {
        val schedule = ReturnSchedule(timer)
        schedule.reconcile(wifiUp, onStandby)
        schedule.due(schedule.now())
        schedule.reconcile(wifiUp, onDefault)
        val returned = assertIs<StandbyReturn.Returned>(schedule.now())
        clock = returned.until.value
        assertEquals(Due.Stale, schedule.due(returned))
        assertIs<StandbyReturn.Idle>(schedule.now())
        schedule.reconcile(wifiUp, onStandby)
        assertEquals(0, assertIs<StandbyReturn.Parked>(schedule.now()).step, "a held return did not start over")
    }

    /** Moves off a route that did not hold for long: the first wait of each schedule grows from 1 s to 5 min, and its later ones stay at a minute. */
    @Test
    fun aRouteThatDoesNotHoldIsReturnedToEverLater() {
        val schedule = ReturnSchedule(timer)
        val waits = ArrayList<Long>()
        repeat(8) {
            schedule.reconcile(wifiUp, onStandby)
            val parked = assertIs<StandbyReturn.Parked>(schedule.now())
            waits += (parked.due.value - clock) / SECOND
            clock = parked.due.value
            assertEquals(Due.Ask, schedule.due(parked))
            assertTrue(assertIs<StandbyReturn.Parked>(schedule.now()).due.value - clock <= 60 * SECOND)
            schedule.reconcile(wifiUp, onDefault)
            clock += 5 * SECOND
        }
        assertEquals(listOf<Long>(1, 4, 16, 64, 128, 256, 300, 300), waits)
    }

    /** A route that stops for a while now and then, and works in between, is asked at the first wait each time. */
    @Test
    fun aRouteThatWorksBetweenShortStopsIsReturnedToAtOnce() {
        val schedule = ReturnSchedule(timer)
        repeat(8) {
            assertEquals(if (it == 0) Stop.Long else Stop.Short, schedule.lastStop(STANDBY_WIFI))
            schedule.reconcile(wifiUp, onStandby)
            val parked = assertIs<StandbyReturn.Parked>(schedule.now())
            assertEquals(1L, (parked.due.value - clock) / SECOND, "the first wait after stop $it")
            clock = parked.due.value
            schedule.due(parked)
            schedule.reconcile(wifiUp, onDefault)
            clock += 61 * SECOND
        }
        assertEquals(Stop.Long, schedule.lastStop(STANDBY_ETHERNET), "a stop of another network")
        val returned = assertIs<StandbyReturn.Returned>(schedule.now())
        clock = returned.until.value
        schedule.due(returned)
        assertEquals(Stop.Long, schedule.lastStop(STANDBY_WIFI), "a stop ten minutes ago still counts")
    }

    /** A route away for longer than a short stop says nothing of the next one: it is left as fast as at first, and asked ever later. */
    @Test
    fun aLongStopIsNotAShortOne() {
        val schedule = ReturnSchedule(timer)
        schedule.reconcile(wifiUp, onStandby)
        repeat(5) {
            val parked = assertIs<StandbyReturn.Parked>(schedule.now())
            clock = parked.due.value
            schedule.due(parked)
        }
        schedule.reconcile(wifiUp, onDefault)
        assertEquals(Stop.Long, schedule.lastStop(STANDBY_WIFI))
        clock += 61 * SECOND
        schedule.reconcile(wifiUp, onStandby)
        assertEquals(6, assertIs<StandbyReturn.Parked>(schedule.now()).step)
    }

    /** What one network did says nothing of the next: the schedule on another starts at its first wait. */
    @Test
    fun anotherNetworkStartsTheScheduleOver() {
        val schedule = ReturnSchedule(timer)
        schedule.reconcile(wifiUp, onStandby)
        schedule.due(schedule.now())
        schedule.reconcile(wifiUp, onDefault)
        schedule.reconcile(NetworkState.Routable(STANDBY_ETHERNET, InternetAccess.Observed.Confirmed), onStandby)
        assertEquals(0, assertIs<StandbyReturn.Parked>(schedule.now()).step)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
