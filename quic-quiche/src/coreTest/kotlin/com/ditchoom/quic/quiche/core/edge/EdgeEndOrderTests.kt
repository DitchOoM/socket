package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Clocks
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.OwnMigration
import com.ditchoom.quic.PeerMigration
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.HandlerStart
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.LeafCert
import com.ditchoom.quic.quiche.core.conn.HandshakeFacts
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HandshakeWent
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.Negotiation
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.conn.QlogWay
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.trace.LiveTraces
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/**
 * The order in which a connection's end reaches its callers. A waiter resumed by the end runs on an unconfined
 * dispatcher here, so it runs inside [EdgeState.ended] at the instant it is woken: whatever it sees is exactly what
 * [EdgeState.ended] had published by then, with no other thread to win or lose a race.
 */
class EdgeEndOrderTests {
    @Test
    fun aParkedAcceptWokenByTheEndSeesTheEndAlreadyPublished() =
        recordedBlocking {
            val edge =
                EdgeState(
                    BufferFactory.deterministic().allocate(ALPN.bytes),
                    TraceCapture.Off,
                    TicketHome.NoneCome,
                    ChainHome.NotKept,
                    watch = EdgeWatch(Clocks.System.marks),
                )
            val accept =
                async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    try {
                        edge.incoming.receiveAny()
                        Seen.Returned
                    } catch (closed: QuicCloseException) {
                        Seen.Failed(closed.end, edge.state.value)
                    }
                }
            val end = ConnEnd.ByLocal(QuicError.NoError)
            edge.ended(end, HeldReads(emptyMap(), emptyMap()), CloseOutcome.NotAsked, HandshakeFate.NotCompleted)
            val seen = assertIs<Seen.Failed>(accept.await())
            assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError), seen.reason)
            assertEquals(seen.reason, assertIs<ConnectionPhase.Closed>(seen.state).end)
        }

    @Test
    fun anEndThatCarriesACompletedHandshakeStartsItsHandlerAndKeepsWhatTheHandshakeSettled() {
        val edge =
            EdgeState(
                BufferFactory.deterministic().allocate(ALPN.bytes),
                TraceCapture.Off,
                TicketHome.NoneCome,
                ChainHome.NotKept,
                watch = EdgeWatch(Clocks.System.marks),
            )
        val facts =
            HandshakeFacts(ApplicationProtocol("test"), NOT_OFFERED, LeafCert.NotPresented, Negotiation.None, PeerMigration.Allows, WENT)
        val end = ConnEnd.ByPeerApplication(QuicAppErrorCode(7L))
        edge.ended(end, HeldReads(emptyMap(), emptyMap()), CloseOutcome.NotAsked, HandshakeFate.Completed(facts))
        assertEquals<HandlerStart>(HandlerStart.Now, edge.start.value, "a server offers a connection whose handshake completed")
        assertEquals(ApplicationProtocol("test"), assertIs<HandshakeRecord.Settled>(edge.handshake.value).applicationProtocol)
    }

    @Test
    fun anEndThatCarriesNoCompletedHandshakeStartsNoHandler() {
        val edge =
            EdgeState(
                BufferFactory.deterministic().allocate(ALPN.bytes),
                TraceCapture.Off,
                TicketHome.NoneCome,
                ChainHome.NotKept,
                watch = EdgeWatch(Clocks.System.marks),
            )
        val end = ConnEnd.ByPeerApplication(QuicAppErrorCode(7L))
        edge.ended(end, HeldReads(emptyMap(), emptyMap()), CloseOutcome.NotAsked, HandshakeFate.NotCompleted)
        assertEquals<HandlerStart>(HandlerStart.Never, edge.start.value)
    }

    /** quiche's writer belongs to the process: another connection's qlog is nothing this close waits for. */
    @Test
    fun aConnectionWithoutAGatheredQlogWaitsForNoneThoughAnotherWritesOne() {
        LiveTraces.qlogStarted()
        try {
            for (qlog in listOf(Qlog.None, Qlog.File(QlogWay.Through))) {
                val edge =
                    EdgeState(
                        BufferFactory.deterministic().allocate(ALPN.bytes),
                        TraceCapture.Off,
                        TicketHome.NoneCome,
                        ChainHome.NotKept,
                        watch = EdgeWatch(Clocks.System.marks),
                    )
                edge.released(qlog)
                assertTrue(edge.freed.isCompleted, "$qlog")
            }
        } finally {
            LiveTraces.qlogEnded()
        }
    }

    /** What an end whose handshake completed says of moving is decided at once and kept: what it chose, its engine, what the peer said. */
    @Test
    fun theMigrationAHandshakeSettlesIsKeptAsDecided() {
        for (
        (own, engine, peer, expected) in
        listOf(
            Quad(OwnMigration.Willing, MigrationSupport.Available, PeerMigration.Allows, QuicMigration.Possible),
            Quad(OwnMigration.Willing, MigrationSupport.Available, PeerMigration.Forbids, QuicMigration.PeerForbids),
            Quad(OwnMigration.Willing, MigrationSupport.Unavailable, PeerMigration.Allows, QuicMigration.EngineCannot),
            Quad(OwnMigration.SwitchedOff, MigrationSupport.Available, PeerMigration.Allows, QuicMigration.SwitchedOff),
        )
        ) {
            val edge =
                EdgeState(
                    BufferFactory.deterministic().allocate(ALPN.bytes),
                    TraceCapture.Off,
                    TicketHome.NoneCome,
                    ChainHome.NotKept,
                    watch = EdgeWatch(TestTimeSource()),
                    own = own,
                    engine = engine,
                )
            val facts = HandshakeFacts(ApplicationProtocol("test"), NOT_OFFERED, LeafCert.NotPresented, Negotiation.None, peer, WENT)
            edge.ended(
                ConnEnd.ByPeerApplication(QuicAppErrorCode(7L)),
                HeldReads(emptyMap(), emptyMap()),
                CloseOutcome.NotAsked,
                HandshakeFate.Completed(facts),
            )
            assertEquals(expected, assertIs<HandshakeRecord.Settled>(edge.handshake.value).migration, "$own, $engine, $peer")
        }
    }

    private data class Quad(
        val own: OwnMigration,
        val engine: MigrationSupport,
        val peer: PeerMigration,
        val expected: QuicMigration,
    )

    private sealed interface Seen {
        data object Returned : Seen

        class Failed(
            val reason: QuicConnectionEnd,
            val state: ConnectionPhase,
        ) : Seen
    }

    private companion object {
        const val ALPN = 32
        val NOT_OFFERED = QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered)
        val WENT = HandshakeWent(RttSample.None, 40.milliseconds, LinkClass.Ethernet, probes = 0)
    }
}
