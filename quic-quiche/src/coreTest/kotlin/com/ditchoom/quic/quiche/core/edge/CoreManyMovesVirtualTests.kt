package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * One connection moves twelve times in one virtual run, its ends allowing four and two ids: every move validates and
 * lands, whatever the ids the client's left paths held at the peer.
 */
class CoreManyMovesVirtualTests {
    @Test
    fun twelveMovesLandAgainstAPeerThatAllowsFourIds() = movesLand(4L)

    @Test
    fun twelveMovesLandAgainstAPeerThatAllowsTwoIds() = movesLand(2L)

    private fun movesLand(limit: Long) =
        VirtualPair.with(OPTIONS.withActiveConnectionIdLimit(limit)) { pair ->
            var marks = emptyList<String>()
            val reading =
                launch {
                    while (true) {
                        marks = marks(pair)
                        yield()
                    }
                }
            try {
                for (move in 1..MOVES) {
                    pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
                    pair.runUntil(within = 10.seconds) {
                        marks.count { it == "Migrated" } >= move || pair.client.connection.end() is EdgeEnd.Ended
                    }
                    assertIs<EdgeEnd.Open>(pair.client.connection.end(), "move $move ended the connection: $marks")
                    assertEquals(move, marks.count { it == "Migrated" }, "move $move did not land: $marks")
                    pair.runFor(1.seconds)
                }
            } finally {
                reading.cancel()
            }
        }

    private suspend fun marks(pair: VirtualPair): List<String> {
        val recorded = ArrayList<TraceEvent>()
        pair.client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    private companion object {
        const val MOVES = 12
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
        val OPTIONS =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
    }
}
