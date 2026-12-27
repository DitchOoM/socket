package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client that moves and has no spare destination id never reuses an old one on the new path (RFC 9000 §9.5): it waits
 * while its peer can still hand it one, and ends as NoUsablePath the moment none can come.
 */
class CoreStrandedVirtualTests {
    private val limitTwo =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withActiveConnectionIdLimit(2)

    @Test
    fun aMoveWithNoSpareIdOnADeadLinkEndsAtOnceAsNoUsablePathWithoutSendingOnTheNewPath() =
        VirtualPair.with(limitTwo) { pair ->
            pair.runFor(1.seconds)
            assertEquals(1L, pair.clientSpareIds(), "one spare at the limit of two")
            pair.lose(End.Client, 100_000)
            pair.lose(End.Server, 100_000)
            move(pair)
            pair.runFor(2.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "a probe in flight is no reason to end")
            val before = pair.sentBy(End.Client).size
            move(pair)
            pair.runUntil(within = 1.milliseconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals(ConnEnd.NoUsablePath, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertEquals(before, pair.sentBy(End.Client).size, "nothing left the client on the new path")
        }

    @Test
    fun aMoveWithNoSpareIdOnALiveLinkWaitsForTheIdAndMigrates() =
        VirtualPair.with(limitTwo, oneWay = 100.milliseconds) { pair ->
            val serverSide = pair.accept()
            var migrated = 0
            val counting =
                launch {
                    while (true) {
                        migrated = marks(pair).count { it == "Migrated" }
                        yield()
                    }
                }
            try {
                move(pair)
                pair.runUntil { migrated == 1 }
                // The id the first move retired is not replaced yet: its RETIRE_CONNECTION_ID has only just reached the peer.
                pair.runFor(110.milliseconds)
                assertEquals(0L, pair.clientSpareIds())
                move(pair)
                val ended = pair.client.connection.end()
                assertIs<EdgeEnd.Open>(ended, "no id yet, but the peer was heard a moment ago")
                pair.runFor(2.seconds)
                val after = pair.client.connection.end()
                assertIs<EdgeEnd.Open>(after, "ended: ${(after as? EdgeEnd.Ended)?.end} spare=${pair.clientSpareIds()} migrated=$migrated")
                pair.runUntil(within = 5.seconds) { migrated == 2 }
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertIs<EdgeEnd.Open>(serverSide.end())
            } finally {
                counting.cancel()
            }
            var seen = emptyList<String>()
            launch { seen = marks(pair) }
            pair.runUntil { seen.isNotEmpty() }
            assertTrue("Held" in seen, "the socket waited for an id before it moved: $seen")
        }

    /**
     * On a link that delivers only what is addressed to the port the client's socket holds, as real sockets do: a move
     * made before the peer's spare id arrived would leave the only address the peer can send that id to. The socket
     * stays there until the id comes, then moves, and the connection migrates.
     */
    @Test
    fun aMoveWithNoSpareIdStaysWhereThePeerCanSendTheIdUntilItArrives() =
        VirtualPair.with(limitTwo, oneWay = 100.milliseconds, delivery = Delivery.ToAddress) { pair ->
            var migrated = 0
            val counting =
                launch {
                    while (true) {
                        migrated = marks(pair).count { it == "Migrated" }
                        yield()
                    }
                }
            try {
                move(pair)
                pair.runUntil { migrated == 1 }
                // The id the first move retired is not replaced yet: its RETIRE_CONNECTION_ID has only just reached the peer.
                pair.runFor(110.milliseconds)
                assertEquals(0L, pair.clientSpareIds())
                val port = pair.clientPort()
                move(pair)
                pair.runFor(10.milliseconds)
                assertEquals(port, pair.clientPort(), "the socket waits for the id where the peer sends it")
                pair.runUntil(within = 5.seconds) {
                    migrated == 2 || pair.client.connection.end() is EdgeEnd.Ended
                }
                val after = pair.client.connection.end()
                assertIs<EdgeEnd.Open>(after, "ended: ${(after as? EdgeEnd.Ended)?.end} migrated=$migrated")
                assertTrue(pair.clientPort() != port, "the socket moved once the id came")
            } finally {
                counting.cancel()
            }
        }

    @Test
    fun theServerIssuesSparesUpToThePeersLimit() =
        VirtualPair.with(limitTwo.withActiveConnectionIdLimit(8)) { pair ->
            pair.runFor(1.seconds)
            assertEquals(7L, pair.clientSpareIds())
        }

    private fun move(pair: VirtualPair) = pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())

    private suspend fun marks(pair: VirtualPair): List<String> {
        val recorded = ArrayList<TraceEvent>()
        pair.client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    private companion object {
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}
