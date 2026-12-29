package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.transport.network.RouteWake
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a schedule's wait holds: a coroutine while the schedule wants to be woken, none before and after. The test says when a time has come. */
class DueWaitTests {
    private val came = HashMap<Long, CompletableDeferred<Unit>>()
    private val timer =
        object : FeedTimer {
            override fun now(): Nanos = Nanos(0)

            override fun sleepless(): Nanos = now()

            override suspend fun until(at: Nanos) = timeOf(at.value).await()
        }
    private val waits = CoroutineScope(Dispatchers.Unconfined + Job())
    private var pokes = 0
    private val wait = DueWait(waits, timer) { pokes++ }

    @AfterTest
    fun over() = waits.cancel()

    @Test
    fun aScheduleThatWantsNothingHoldsNoCoroutine() {
        wait.follow(RouteWake.Never)
        assertEquals(0, running())
        wait.follow(at(5))
        assertEquals(1, running())
        wait.follow(RouteWake.Never)
        assertEquals(0, running())
    }

    @Test
    fun whatFellDueIsTakenOnceAndHoldsNothingAfter() {
        wait.follow(at(5))
        assertEquals(0, taken())
        timeOf(5).complete(Unit)
        assertEquals(1, pokes)
        assertEquals(0, running())
        assertEquals(1, taken())
        assertEquals(0, taken())
    }

    /** The same state is waited for once, however often the feed asks; another one replaces it, and the first one's time wakes nobody. */
    @Test
    fun anotherStateReplacesTheOneWaitedFor() {
        val first = at(5)
        wait.follow(first)
        wait.follow(at(5))
        assertEquals(1, running())
        wait.follow(at(9))
        assertEquals(1, running())
        timeOf(5).complete(Unit)
        assertEquals(0, pokes)
        timeOf(9).complete(Unit)
        assertEquals(1, taken())
    }

    private fun timeOf(at: Long) = came.getOrPut(at) { CompletableDeferred() }

    private fun running(): Int =
        waits.coroutineContext[Job]!!
            .children
            .count { it.isActive }

    /** The time that came and was taken may be wanted once more, by a clock that woke early. */
    @Test
    fun aTimeThatWasTakenIsWaitedForAgainIfItIsStillWanted() {
        wait.follow(at(5))
        timeOf(5).complete(Unit)
        assertEquals(1, taken())
        came.clear()
        wait.follow(at(5))
        assertEquals(1, running())
    }

    private fun at(nanos: Long): RouteWake = RouteWake.At(com.ditchoom.sansio.Nanos(nanos))

    private fun taken(): Int {
        var times = 0
        CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) { wait.taken { times++ } }
        return times
    }
}
