package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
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
    private val wait = DueWait<String>(waits, timer) { pokes++ }

    @AfterTest
    fun over() = waits.cancel()

    @Test
    fun aScheduleThatWantsNothingHoldsNoCoroutine() {
        wait.follow(DueAt.Never)
        assertEquals(0, running())
        wait.follow(DueAt.Time("parked", Nanos(5)))
        assertEquals(1, running())
        wait.follow(DueAt.Never)
        assertEquals(0, running())
    }

    @Test
    fun whatFellDueIsTakenOnceAndHoldsNothingAfter() {
        wait.follow(DueAt.Time("parked", Nanos(5)))
        assertEquals(emptyList(), taken())
        timeOf(5).complete(Unit)
        assertEquals(1, pokes)
        assertEquals(0, running())
        assertEquals(listOf("parked"), taken())
        assertEquals(emptyList(), taken())
    }

    /** The same state is waited for once, however often the feed asks; another one replaces it, and the first one's time wakes nobody. */
    @Test
    fun anotherStateReplacesTheOneWaitedFor() {
        val first = DueAt.Time("first", Nanos(5))
        wait.follow(first)
        wait.follow(DueAt.Time(first.armed, first.at))
        assertEquals(1, running())
        wait.follow(DueAt.Time("second", Nanos(9)))
        assertEquals(1, running())
        timeOf(5).complete(Unit)
        assertEquals(0, pokes)
        timeOf(9).complete(Unit)
        assertEquals(listOf("second"), taken())
    }

    private fun timeOf(at: Long) = came.getOrPut(at) { CompletableDeferred() }

    private fun running(): Int =
        waits.coroutineContext[Job]!!
            .children
            .count { it.isActive }

    private fun taken(): List<String> {
        val all = ArrayList<String>()
        CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) { wait.taken { all += it } }
        return all
    }
}
