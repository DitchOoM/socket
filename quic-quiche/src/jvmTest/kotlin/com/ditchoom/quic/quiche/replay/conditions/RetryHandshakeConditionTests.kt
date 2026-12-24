package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.edge.PoolRuns
import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A handshake through a server that answers the first Initial with a Retry, on virtual time and quiche's own clock: the link
 * carries the Initial and the Retry (5 ms each way) and then goes dark for [LOST_FOR] (the client's Initial that carries the
 * token is lost) or for good.
 */
class RetryHandshakeConditionTests {
    /** The server falls silent after its Retry: the connect ends at its handshake bound and every run it took is back. */
    @Test
    fun aConnectWhoseServerFallsSilentAfterItsRetryEndsAtItsBoundAndGivesEveryRunBack() {
        val before = PoolRuns.out()
        val replayed = ConditionReplay(retried(Duration.INFINITE), serverConfig = RETRY, factory = BufferPool.io).run()
        val outcome = replayed.outcome
        assertIs<Outcome.Ended>(outcome, replayed.describe())
        assertEquals(ConnEnd.HandshakeTimedOut::class, outcome.end, replayed.describe())
        assertTrue(outcome.at <= 10.seconds + 10.milliseconds, "ended at ${outcome.at}: ${replayed.describe()}")
        assertEquals(before, PoolRuns.out(), "runs out after the connect ended at its bound: ${replayed.describe()}")
    }

    /**
     * One lost datagram, the client's first flight after the Retry: without it the handshake would complete in about 30 ms; a
     * timer of the client's sends it again and the handshake completes, long before the connect's 15 s bound.
     */
    @Test
    fun aRetryHandshakeWhoseFirstFlightAfterTheRetryIsLostCompletesOnTheClientsTimer() {
        val replayed = ConditionReplay(retried(LOST_FOR), serverConfig = RETRY).run()
        val established = replayed.established.singleOrNull() ?: error("never established: ${replayed.describe()}")
        assertTrue(established > 100.milliseconds, "the flight was not lost: established at $established: ${replayed.describe()}")
        assertTrue(established < 1.seconds, "established at $established: ${replayed.describe()}")
    }

    private fun retried(lostFor: Duration): Conditions {
        val delay = DelayRange(5.milliseconds, 5.milliseconds)
        val carried = LinkWindow.Flowing(Duration.ZERO, FIRST_FLIGHTS, delay, PerMille(0), PerMille(0))
        val darkUntil = if (lostFor.isFinite()) FIRST_FLIGHTS + lostFor else 20.seconds
        val dark = LinkWindow.Outage(FIRST_FLIGHTS, darkUntil)
        val rest =
            if (lostFor.isFinite()) {
                listOf(LinkWindow.Flowing(darkUntil, 20.seconds, delay, PerMille(0), PerMille(0)))
            } else {
                emptyList()
            }
        return Conditions(
            name = "a Retry handshake",
            source = "synthetic",
            family = Family.V4,
            evidence = Evidence.BothEnds,
            start = NetUp(NetHandle(NetKind.Wifi, 1), Validation.Validated),
            echoEvery = 500.milliseconds,
            idleTimeout = 30.seconds,
            link = listOf(carried, dark) + rest,
            os = emptyList(),
            runFor = 20.seconds,
        )
    }

    private companion object {
        val RETRY = { clocks: Clocks -> ServerConfig(addressValidation = AddressValidation.Retry(), clocks = clocks) }

        /** The Initial arrives at 5 ms and the Retry at 10 ms: the client's second datagram is sent at 10 ms and would arrive at 15. */
        val FIRST_FLIGHTS = 11.milliseconds
        val LOST_FOR = 20.milliseconds
    }
}
