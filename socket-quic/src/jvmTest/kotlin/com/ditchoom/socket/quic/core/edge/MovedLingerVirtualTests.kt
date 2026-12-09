package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.PmtuDiscovery
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.trace.TraceEvent
import com.ditchoom.socket.trace.TraceSink
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The linger after a close is three probe timeouts of the path the connection closed on (RFC 9000 §10.2), not of a
 * path it had left: a client that moved from a slow path to a fast one lingers on the fast path's time. Real core ends
 * over virtual time.
 */
class MovedLingerVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    @Test
    fun theLingerAfterACloseOnAMovedPathIsThreeProbeTimeoutsOfThatPath() =
        VirtualPair.with(options, oneWay = SLOW) { pair ->
            pair.accept()
            pair.runFor(SLOW * 10)
            pair.oneWay = FAST
            var migrated = 0
            val counting = launch { while (true) migrated = migrations(pair) }
            pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
            pair.runUntil(within = 5.seconds) { migrated == 1 }
            counting.cancel()
            // Enough round trips on the fast path for its smoothed round trip to settle near its own.
            pair.runFor(FAST * 40)

            val asked = pair.now()
            launch { pair.client.connection.close(QuicError.NoError) }
            pair.runUntil(within = 10.seconds) { !pair.client.scope.isActive }
            val lingered = (pair.now() - asked).nanoseconds
            assertTrue(
                lingered >= FAST * 2 * 3,
                "the linger lasted $lingered: three PTOs of the fast path are at least three of its round trips",
            )
            assertTrue(
                lingered < SLOW * 2 * 3,
                "the linger lasted $lingered, three round trips of the slow path the connection had left (${SLOW * 2 * 3})",
            )
        }

    private suspend fun migrations(pair: VirtualPair): Int {
        var count = 0
        pair.client.connection.dumpFlight(TraceSink { if (it is TraceEvent.PathState && it.phase == "Migrated") count++ })
        return count
    }

    private companion object {
        val SLOW = 200.milliseconds
        val FAST = 10.milliseconds
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}
