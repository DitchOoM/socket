@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Closes at the edges of the close point, on a real core client and server over a 60 ms round trip, on virtual time:
 * the peer's close arriving mid-flush, a typed frame cut short, a datagram after the point, and a report of the
 * handshake that throws at the end.
 */
class CloseEdgeVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aConnectionFlushingWhenThePeersCloseArrivesKeepsItsIdsThroughTheDrainAndSendsNothing() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            var returned = false
            launch {
                pair.client.connection.close(CloseChoice.Graceful(10.seconds.inWholeNanoseconds, DrainUntil.PeerDone))
                returned = true
            }
            pair.runFor(10.milliseconds)
            assertEquals(false, returned, "the client flushes, waiting for the peer")
            launch { serverSide.close(QuicError.ApplicationError(APP_CODE)) }
            pair.runUntil { returned }
            val told = pair.now()
            assertIs<Life.Lingering>(
                pair.client.parts.conn
                    .life(),
                "the client keeps its ids while it drains",
            )
            pair.runFor(pair.oneWay * 3)
            assertIs<Life.Lingering>(
                pair.client.parts.conn
                    .life(),
                "the drain lasts three probe timeouts",
            )
            assertTrue(pair.sentBy(End.Client, told).isEmpty(), "a draining endpoint sends nothing")
        }

    @Test
    fun aDatagramAfterTheClosePointIsRefusedNotSaidToBeSent() =
        VirtualPair.with(options.withDatagrams(DatagramSupport.Enabled())) { pair ->
            pair.accept()
            val channel = pair.client.connection.datagramChannel()
            launch { pair.client.connection.close(CloseChoice.Graceful(10.seconds.inWholeNanoseconds, DrainUntil.PeerDone)) }
            pair.runFor(10.milliseconds)
            var refusal: QuicCloseCircumstance = QuicCloseCircumstance.Unstated
            launch {
                // A refused send leaves the datagram the caller's: it frees it.
                val datagram =
                    BufferPool.io
                        .allocate(8.bytes)
                        .apply { writeLong(1L) }
                        .also { it.resetForRead() }
                refusal = assertFailsWith<QuicCloseException> { channel.sendRaising(datagram) }.circumstance
                datagram.freeNativeMemory()
            }
            pair.runUntil { refusal != QuicCloseCircumstance.Unstated }
            assertEquals<QuicCloseCircumstance>(QuicCloseCircumstance.Ended, refusal)
        }

    @Test
    fun aReportOfTheHandshakeThatThrowsAtTheEndStillPublishesTheEnd() =
        VirtualPair.with(options, start = PairStart.Started, clientApi = { StatsFailWhileDraining(it) }) { pair ->
            // The server's flight that completes the client's handshake and the server's close reach the client together.
            pair.hold(End.Server)
            pair.runUntil { pair.heldFrom(End.Server) > 0 }
            val flight = pair.heldFrom(End.Server)
            pair.server.parts.beginShutdown()
            pair.runUntil { pair.heldFrom(End.Server) > flight }
            pair.release(End.Server)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.ProcessingFailed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
        }

    @Test
    fun aSessionTicketThatArrivesWithThePeersCloseIsKept() =
        VirtualPair.with(options, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }, start = PairStart.Started) { pair ->
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Established }
            // What the server sends once its handshake completes, its ticket among it, and its close arrive together.
            pair.hold(End.Server)
            var accepted: CoreConnection? = null
            launch { accepted = pair.accept() }
            pair.runUntil { accepted != null && pair.heldFrom(End.Server) > 0 }
            val serverSide = checkNotNull(accepted)
            pair.runFor(5.milliseconds)
            val flight = pair.heldFrom(End.Server)
            var closed = false
            launch {
                serverSide.close(QuicError.ApplicationError(APP_CODE))
                closed = true
            }
            pair.runUntil { closed }
            assertTrue(pair.heldFrom(End.Server) > flight, "the server's close is held behind its ticket")
            pair.release(End.Server)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value, "the ticket was kept")
            assertIs<ConnEnd.ByPeerApplication>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
        }

    /** quiche's path statistics fail once quiche drains: the report of a handshake that completed in the closing batch throws. */
    private class StatsFailWhileDraining(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun connPathStats(
            conn: QuicheConn,
            pathIdx: Long,
        ): QuicPathStats? {
            if (inner.connIsDraining(conn)) throw IllegalStateException()
            return inner.connPathStats(conn, pathIdx)
        }
    }

    private companion object {
        const val APP_CODE = 6L
        const val WINDOW = 16 * 1024
    }
}
