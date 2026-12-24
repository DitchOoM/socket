package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.edge.TrackedFactory
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.openDescriptors
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.socketsAmong
import com.ditchoom.quic.quiche.core.testing.testNetStack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The case that made a descriptor check of cancelled connects fail on macOS now and then: a client LoopSet starts its next
 * slot's loop in the middle of the work, which adds one descriptor to the process, and it is a poller, not a socket, kept for
 * the set's life. Forced here by placing the set's second loop between two looks at the descriptors.
 */
class SecondLoopStartTests {
    @Test
    fun theSecondLoopOfASetStartingLateAddsOnePollerAndNoSocket() {
        val factory = TrackedFactory()
        val set = LoopSet(2, clock = realClock, stack = testNetStack, placing = LoopPlacing.Spread)
        val api = platformQuicheApi()
        val first = assertIs<Placement.Placed>(set.place(factory, api)).running
        val before = openDescriptors()
        val second = assertIs<Placement.Placed>(set.place(factory, api)).running
        val grown = openDescriptors() - before
        // The assertion a sweep used to make (no descriptor beyond the baseline) is red for this case ...
        assertTrue(grown.isNotEmpty(), "the second loop started no poller: $grown")
        // ... and the exact one holds: what grew is pollers, no socket.
        assertEquals(emptySet(), socketsAmong(grown), "descriptors the second loop added: $grown")
        assertTrue(first.loop !== second.loop, "both places landed on one loop")
        set.stop()
    }
}
