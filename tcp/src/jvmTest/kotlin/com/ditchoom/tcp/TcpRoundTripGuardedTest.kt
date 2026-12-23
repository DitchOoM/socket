package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.guardLoops
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The TCP loop that serves a round trip is never parked by blocking work: a failure names the loop and the stack. On the JVM alone,
 * because the guard reads the loops' stacks through `java.lang.management`: Android has none, and elsewhere the guard watches nothing.
 */
class TcpRoundTripGuardedTest {
    @Test
    fun theLoopOfARoundTripIsNeverBlocked() =
        runTest {
            val net = FakeNetwork(this)
            val (during, _) = guardLoops { roundTrip(net, TransportConfig.Default.leaked()) }
            assertIs<LinkStats.Counted>(during)
        }
}
