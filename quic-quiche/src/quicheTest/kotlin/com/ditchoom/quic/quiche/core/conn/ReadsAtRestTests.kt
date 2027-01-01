package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.IdleMemory
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.sched.loopPort
import com.ditchoom.quic.quiche.core.testing.FakePoller
import kotlin.test.Test
import kotlin.test.assertEquals

/** One tick for all connections of a loop, and none while no connection keeps a buffer. */
class ReadsAtRestTests {
    private var now = Nanos(0L)
    private val port = loopPort(FakePoller(), { Nanos(0L) })
    private val list = RestList.OfLoop(ReadsAtRest(), port) { now }

    /** A connection on [list], and how often it was asked for its buffer. */
    private class Reads(
        list: RestList,
    ) {
        var givenBack = 0
        val seat = RestSeat { givenBack++ }.also { it.on(list) }
    }

    private fun due(): Long {
        port.fireDue(now)
        return port.nextDue(now).fold({ NONE }, { it })
    }

    @Test
    fun aLoopWithNothingKeptHasNoTick() = assertEquals(NONE, due())

    @Test
    fun allConnectionsShareOneTickAndTheLastToLeaveEndsIt() {
        val quiet = List(100) { Reads(list) }
        val busy = Reads(list)
        quiet.forEach { it.seat.read() }
        now = Nanos(1L)
        busy.seat.read()
        assertEquals(KEPT, due(), "one for all, counted from the first")
        now = Nanos(KEPT)
        assertEquals(2 * KEPT, due(), "all read since the tick was armed")
        busy.seat.read()
        now = Nanos(2 * KEPT)
        assertEquals(3 * KEPT, due(), "one still reads")
        assertEquals(List(100) { 1 }, quiet.map { it.givenBack })
        assertEquals(0, busy.givenBack)
        now = Nanos(3 * KEPT)
        assertEquals(NONE, due(), "nobody keeps a buffer: nothing wakes the loop")
        assertEquals(1, busy.givenBack)
    }

    @Test
    fun oneThatReadsAfterTheTickEndedArmsItAgain() {
        val reads = Reads(list)
        reads.seat.read()
        now = Nanos(KEPT)
        due()
        now = Nanos(2 * KEPT)
        assertEquals(NONE, due())
        reads.seat.read()
        assertEquals(3 * KEPT, due())
        assertEquals(1, reads.givenBack)
    }

    @Test
    fun aLoopKeepsABufferForSoManyConnectionsAndNoMoreHoweverOftenTheyRead() {
        val all = List(ReadsAtRest.MOST_KEPT + 44) { Reads(list) }
        repeat(3) { round ->
            assertEquals(ReadsAtRest.MOST_KEPT, all.count { it.seat.read() == RestRoom.Free }, "round $round")
            now = Nanos((round + 1) * KEPT)
            due()
        }
        now = Nanos(4 * KEPT)
        assertEquals(NONE, due(), "nobody read since")
        assertEquals(RestRoom.Free, all.last().seat.read(), "the places are free again")
    }

    private companion object {
        const val NONE = -1L
        const val KEPT = IdleMemory.KEPT_NANOS
    }
}
