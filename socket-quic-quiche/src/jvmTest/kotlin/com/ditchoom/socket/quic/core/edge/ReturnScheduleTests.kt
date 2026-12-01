package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.Pinning
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The return schedule on its own, on a clock the test sets: what each wake does, and what a stale one does not. */
class ReturnScheduleTests {
    private var clock = 0L
    private val timer =
        object : FeedTimer {
            override fun now(): Nanos = Nanos(clock)

            override suspend fun until(at: Nanos) = Unit
        }
    private val wifiUp = NetworkState.Routable(STANDBY_WIFI, InternetAccess.Observed.Confirmed)
    private val onStandby =
        Carried(SocketTicket(2), ANY_V4, STANDBY_CELLULAR, SocketPin.Network(STANDBY_CELLULAR, PinHandle.Channel { Pinning.Pinned }))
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

    /** A move onto the standby link during a return's hold-down resumes the schedule where it stood: a flap. */
    @Test
    fun aMoveOntoTheStandbyLinkDuringTheHoldDownResumesTheSchedule() {
        val schedule = ReturnSchedule(timer)
        schedule.reconcile(wifiUp, onStandby)
        schedule.due(schedule.now())
        schedule.reconcile(wifiUp, onDefault)
        schedule.reconcile(wifiUp, onStandby)
        assertEquals(1, assertIs<StandbyReturn.Parked>(schedule.now()).step)
    }
}
