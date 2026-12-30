package com.ditchoom.http.client

import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a caller costs that waits for a permit: the same whoever waits already, told by what the thread allocates. */
class PermitsAllocationTest {
    private class PerWaiter(
        val comes: Long,
        val leaves: Long,
    )

    /** Bytes for each of [waiters] that come, and for each that leaves again: half by a cancel, half with a permit. */
    private fun perWaiter(waiters: Int): PerWaiter =
        runBlocking {
            val rounds =
                AllocationWindows.phasesOn(Thread.currentThread().id, windows = 2, phases = 2, warm = 1) { round ->
                    val permits = Permits(1)
                    check(permits.tryAcquire())
                    val jobs = ArrayList<Job>(waiters)
                    var served = 0
                    round.measure(COMING) {
                        repeat(waiters) {
                            jobs +=
                                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                                    permits.acquire()
                                    served++
                                }
                        }
                    }
                    round.measure(LEAVING) {
                        for (i in jobs.indices step 2) jobs[i].cancel()
                        repeat(waiters / 2) { permits.release() }
                    }
                    assertEquals(waiters / 2, served)
                }
            PerWaiter(rounds.smallest(COMING) / waiters, rounds.smallest(LEAVING) / waiters)
        }

    @Test
    fun aWaiterCostsTheSameWhateverTheQueueHolds() {
        val few = perWaiter(waiters = 1_000)
        val many = perWaiter(waiters = 20_000)
        // A copy of the queue for each is some 40,000 bytes on average here.
        assertTrue(many.comes < few.comes + 1_000, "${many.comes} bytes for each caller that comes, ${few.comes} behind few")
        assertTrue(many.leaves < few.leaves + 1_000, "${many.leaves} bytes for each caller that leaves, ${few.leaves} behind few")
    }

    private companion object {
        const val COMING = 0
        const val LEAVING = 1
    }
}
