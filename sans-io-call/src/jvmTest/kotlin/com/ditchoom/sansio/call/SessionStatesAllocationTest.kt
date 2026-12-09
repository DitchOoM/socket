package com.ditchoom.sansio.call

import com.ditchoom.sansio.SessionState
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Setting the state a session enters allocates nothing beyond the state value the session already builds (here made
 * once): the smallest of the measured rounds must be 0 B, so a JIT compile request's one-off charge does not count.
 */
class SessionStatesAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val states = SessionStates()
    private val a = SessionState.Idle
    private val b = SessionState.Connecting(1)

    @Test
    fun enteringAStateAllocatesNothing() {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $PER_ROUND transitions: $perRound")
    }

    private fun round() {
        repeat(PER_ROUND / 2) {
            states.entered(b)
            states.entered(a)
        }
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val PER_ROUND = 10_000
    }
}
