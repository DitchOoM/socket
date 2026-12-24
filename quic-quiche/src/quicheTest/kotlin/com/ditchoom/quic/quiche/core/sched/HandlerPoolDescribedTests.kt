package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.testing.StillClock
import kotlinx.coroutines.Runnable
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains

/** A failure's text names what keeps a handler standing: a thread that never started, and the steps that wait for it. */
class HandlerPoolDescribedTests {
    @Test
    fun aPoolWhoseThreadsNeverStartedSaysSoAndWhatWaits() {
        val pool = HandlerPool(HandlerThreads.Own(1), "held", ::testContained, clock = StillClock, starter = { })
        pool.enter()
        val lane = pool.lane(HandlerOutbox(), LaneName("c"))
        lane.dispatch(EmptyCoroutineContext, Runnable { })
        assertContains(lane.described(), "owner=a ready queue fromLoop=0 fromHolder=0 fromOthers=1")
        assertContains(pool.described(), "thread=never started")
        assertContains(pool.described(), "anywhereEmpty=false")
    }
}
