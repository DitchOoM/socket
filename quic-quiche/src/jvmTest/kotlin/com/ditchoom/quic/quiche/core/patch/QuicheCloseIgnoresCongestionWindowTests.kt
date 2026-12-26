package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A CONNECTION_CLOSE is not held back by the congestion window (RFC 9002 section 7): a connection closed while a bulk write
 * has filled the window still sends its close, and the peer ends on it, not on its idle timer.
 *
 * Each test fills the client's window with a stream write nobody acknowledges, closes the client, and delivers only what
 * the client sends after the close. Holds since quiche 0.30.2 (a close passes the congestion window there, see upstream 96e7dd51,
 * "Move PTO probe handling to packet generation"), which replaced our patch 0058; the test stays.
 */
class QuicheCloseIgnoresCongestionWindowTests {
    private val env = jvmMigrationSimEnv()

    private fun QuichePairByHand.fillTheClientsWindow() {
        val sent = streamSend(client, QuicStreamId(0), "x".repeat(BULK), fin = false)
        assertTrue(sent > 0, "the client queues bulk data")
        val flights = ArrayList<List<QuichePairByHand.Datagram>>()
        repeat(FLIGHTS) { flights += sends(client) }
        assertTrue(flights.last().isEmpty(), "the window is full: the client has nothing more it may send")
    }

    @Test
    fun aClientClosedWithAFullWindowStillClosesTheServer() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished()
                val finished = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(finished, pair.server)
                pair.settle()
                pair.fillTheClientsWindow()
                assertEquals(0, pair.closeWith(pair.client, QuicError.NoError))

                val close = pair.sends(pair.client)
                assertTrue(close.isNotEmpty(), "the close leaves although the window is full")
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(close, pair.server)
                assertEquals(
                    QuichePairByHand.Ending.ClosedByPeer,
                    pair.ending(pair.server),
                    "the server ends on the client's close; the datagrams were ${close.map { it.packetTypes }}",
                )
            } finally {
                pair.close()
            }
        }

    @Test
    fun aClientNotYetConfirmedClosedWithAFullWindowSendsTheCopyTheServerCanRead() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished()
                val finished = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(finished, pair.server)
                // The server confirmed and discarded its Handshake keys; its HANDSHAKE_DONE has not reached the client.
                pair.fillTheClientsWindow()
                assertEquals(0, pair.closeWith(pair.client, QuicError.NoError))

                val close = pair.sends(pair.client)
                assertTrue(
                    close.any { "1-RTT" in it.packetTypes },
                    "a 1-RTT copy leaves; the datagrams were ${close.map { it.packetTypes }}",
                )
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(close, pair.server)
                assertEquals(
                    QuichePairByHand.Ending.ClosedByPeer,
                    pair.ending(pair.server),
                    "the server ends on the client's close; the datagrams were ${close.map { it.packetTypes }}",
                )
            } finally {
                pair.close()
            }
        }

    private companion object {
        const val BULK = 400_000
        const val FLIGHTS = 3
    }
}
