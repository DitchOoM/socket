package com.ditchoom.quic.quiche.core.life

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.LocalStall
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.DatagramWriter
import com.ditchoom.quic.quiche.core.edge.publicEndOf
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.Room
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TlsAlert
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val idleEnd = ConnEnd.IdleTimeout(LocalStall.Unsupported)

class ConnLifeTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val counts = ConnCounts()

    private fun lifeWith(
        noError: CloseChoice = NOW,
        proof: ServerProof = ServerProof(ServerCheckedBy.Nobody),
    ) = ConnLife(q, Linger(BufferPool.io, counts), noError, BufferPool.io, testDriverActions(), proof) { idleEnd }

    private val life = lifeWith()

    /** The ends the close point was told, in order. */
    private val points = ArrayList<ConnEnd>()

    private fun ConnLife.close(
        choice: CloseChoice,
        end: ConnEnd,
        now: Nanos,
    ) = close(choice, end, now) { it, _ -> points += it }

    @Test
    fun quichesEndIsReadInOrderTimedOutPeerLocalThenNothing() {
        assertSame(ConnEnd.NoErrorRecorded, life.quicheEnd())
        api.localError = QuicError.NoError
        assertEquals(QuicError.NoError, assertIs<ConnEnd.ByLocal>(life.quicheEnd()).error)
        api.peerError = QuicError.ProtocolViolation
        assertIs<ConnEnd.ByPeerTransport>(life.quicheEnd())
        api.timedOut = true
        assertIs<ConnEnd.IdleTimeout>(life.quicheEnd())
    }

    /** Which of the two checks passed, and whether the end was read before or after it. */
    private enum class Passes(
        val by: ServerCheckedBy,
        val pass: (ServerProof) -> Unit,
    ) {
        Neither(ServerCheckedBy.Nobody, {}),
        InTls(ServerCheckedBy.Tls, ServerProof::handshakeCompleted),
        InTheConnect(ServerCheckedBy.TheConnect, ServerProof::connectChecked),
    }

    /**
     * The peer's alert about our certificate is the server's refusal only once the server passed the check the client asked for, whichever
     * of the two came first, and never when anybody could have sent it. Any other alert is the peer's close at any time.
     */
    @Test
    fun aRefusedClientCertificateIsToldOnlyByAServerThatWasChecked() {
        for (asked in ServerCheckedBy.entries) {
            for (passes in Passes.entries) {
                for (sender in DatagramWriter.entries) {
                    for (number in 1..255) {
                        val checked = passes != Passes.Neither && passes.by == asked && sender == DatagramWriter.TheHandshakesPeer
                        val refuses = checked && number in setOf(42, 43, 44, 45, 46, 48, 49, 116)
                        val first = ServerProof(asked).also(passes.pass)
                        toldAs(refuses, number, publicEndOf(closedBy(sender, number, first)), "check first: $asked, $passes, $sender")
                        val later = ServerProof(asked)
                        val end = closedBy(sender, number, later)
                        toldAs(false, number, publicEndOf(end), "no check yet: $asked, $passes, $sender")
                        passes.pass(later)
                        toldAs(refuses, number, publicEndOf(end), "close first: $asked, $passes, $sender")
                    }
                }
            }
        }
    }

    /** Only the datagram that brought the close counts: one anybody could have written, before it or behind it, changes nothing. */
    @Test
    fun aDatagramOfAnybodysBesideTheServersCloseTakesNothingFromIt() {
        val life = lifeWith(proof = ServerProof(ServerCheckedBy.Tls).also { it.handshakeCompleted() })
        life.hearsAnybody { }
        api.peerError = QuicError.CryptoError(116)
        life.hearsAnybody { }
        toldAs(true, 116, publicEndOf(life.quicheEnd()), "the server's close came between them")
    }

    private fun closedBy(
        sender: DatagramWriter,
        number: Int,
        proof: ServerProof,
    ): ConnEnd {
        val life = lifeWith(proof = proof)
        api.peerError = null
        val closes = { api.peerError = QuicError.fromTransportCode(0x100L + number) }
        when (sender) {
            DatagramWriter.TheHandshakesPeer -> closes()
            DatagramWriter.Anybody -> life.hearsAnybody(closes)
        }
        return life.quicheEnd()
    }

    private fun toldAs(
        refuses: Boolean,
        number: Int,
        end: QuicConnectionEnd,
        where: String,
    ) {
        if (refuses) {
            assertEquals(TlsAlert(number), assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(end, "$where, alert $number").alert)
        } else {
            assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(end, "$where, alert $number")
        }
    }

    @Test
    fun aPeersCloseReachesThePublicEndWithTheFrameItBlamedAndItsReasonPhrase() =
        recordedBlocking {
            // What www.google.com answers a ClientHello offering h3 with no room for its control stream.
            api.peerError = QuicError.ProtocolViolation
            api.peerCloseFrame = QuicCloseFrameType.Named(CRYPTO_FRAME)
            api.peerCloseReason = REFUSED_LIMIT
            val end = assertIs<ConnEnd.ByPeerTransport>(life.quicheEnd())
            assertEquals(
                QuicConnectionEnd.Closed.ByPeer.Protocol(
                    QuicError.ProtocolViolation,
                    QuicCloseFrameType.Named(CRYPTO_FRAME),
                    REFUSED_LIMIT,
                ),
                publicEndOf(end),
            )
        }

    @Test
    fun aCloseWeIssuedEndsByLocalEvenWhenThePeersCloseArrivesBeforeQuicheReportsClosed() {
        life.close(NOW, BY_LOCAL, Nanos(0L))
        // The peer's CONNECTION_CLOSE crossed ours: quiche, closing, read it and recorded both errors.
        api.localError = QuicError.NoError
        api.peerError = QuicError.NoError
        api.closed = true
        assertEquals(QuicError.NoError, assertIs<ConnEnd.ByLocal>(life.quicheEnd()).error)
    }

    @Test
    fun aCloseAskedAfterThePeerClosedEndsByPeerAndSendsNothing() {
        api.peerError = QuicError.ProtocolViolation
        life.close(NOW, BY_LOCAL, Nanos(0L))
        assertEquals(QuicError.ProtocolViolation, assertIs<ConnEnd.ByPeerTransport>(endOf(assertIs<Life.Closing>(life.view()))).error)
        assertSame(Wire.Draining, life.linger.wire())
        assertEquals(emptyList(), api.closeErrors, "quiche is draining the peer's close: ours is never asked for")
        assertIs<CloseOutcome.EndedFirst>(assertIs<Ending.First>(life.end(ConnEnd.ByPeerTransport(QuicError.ProtocolViolation))).outcome)
    }

    @Test
    fun aCloseQuicheDeclinedEndsAsQuicheSays() {
        api.connCloseResult = QUICHE_ERR_DONE
        life.close(NOW, BY_LOCAL, Nanos(0L))
        assertSame(Wire.Draining, life.linger.wire(), "quiche declined: nothing of ours goes out")
    }

    @Test
    fun theEndIsRecordedOnceAndPublished() {
        assertSame(CloseOutcome.NotAsked, assertIs<Ending.First>(life.end(ConnEnd.LoopStopped)).outcome, "no close was asked")
        assertEquals(Ending.Already, life.end(idleEnd))
        assertSame(ConnEnd.LoopStopped, assertIs<Life.Ended>(life.view()).end)
    }

    @Test
    fun observeReadsQuichesClosedFlag() {
        assertEquals(LifeStep.Open, life.observe())
        api.closed = true
        assertEquals(LifeStep.Closed, life.observe())
    }

    @Test
    fun observeReportsTheDrainOfThePeersCloseBeforeQuicheIsClosed() {
        api.peerError = QuicError.ApplicationError(3)
        assertEquals(LifeStep.Open, life.observe(), "no datagram reached quiche: it is not asked")
        life.heard()
        assertEquals(LifeStep.Draining, life.observe(), "the peer's CONNECTION_CLOSE arrived: quiche drains")
        life.drains(Nanos(LINGER))
        assertIs<Ending.First>(life.end(ConnEnd.ByPeerApplication(QuicAppErrorCode(3))))
        assertIs<Life.Lingering>(life.view(), "the ids stay for quiche's draining time")
        assertEquals(Holding.Ids, life.linger.holds())
        life.linger.late(CLOSE_LENGTH)
        assertEquals(
            0,
            SendBatch(nativeBytes(1500), BatchLimits(1, 1500))
                .also {
                    life.linger.answer(it, Nanos(0L))
                }.pending,
            "a draining endpoint sends nothing",
        )
        assertTrue(!life.linger.due(Nanos(LINGER - 1)))
        assertTrue(life.linger.due(Nanos(LINGER)))
    }

    @Test
    fun aGracefulCloseWaitsForAcknowledgementThenSendsAndAnErrorCloseSendsAtOnce() {
        val graceful = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        graceful.close(GRACEFUL, BY_LOCAL, Nanos(0L))
        assertIs<Life.Flushing>(graceful.view(), "past the close point, flushing")
        graceful.flushStep(Nanos(LIMIT - 1)) { false }
        assertIs<Life.Flushing>(graceful.view(), "data is unacknowledged and the limit has not passed")
        api.streamDataUnacknowledged = false
        graceful.flushStep(Nanos(LIMIT - 1)) { false }
        assertSame(Wire.Sending, graceful.linger.wire(), "acknowledged: quiche took the close")
        assertSame(CloseOutcome.Drained, assertIs<Life.Handed>(graceful.view()).outcome)
        assertEquals(listOf<QuicError>(QuicError.NoError), api.closeErrors)

        val abort = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        abort.close(CloseChoice.Immediate(QuicError.ApplicationError(7)), ConnEnd.ByLocal(QuicError.ApplicationError(7)), Nanos(0L))
        assertSame(Wire.Sending, abort.linger.wire(), "a close with an error does not wait for anything")
        assertSame(CloseOutcome.Immediate, assertIs<Life.Handed>(abort.view()).outcome)
    }

    @Test
    fun aFlushEndsAtItsLimitAndACloseAskedNowCutsIt() {
        val limited = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        limited.close(GRACEFUL, BY_LOCAL, Nanos(0L))
        limited.flushStep(Nanos(LIMIT)) { false }
        assertSame(Wire.Sending, limited.linger.wire(), "the limit passed with data unacknowledged")
        assertSame(CloseOutcome.LimitReached, assertIs<Life.Handed>(limited.view()).outcome)

        val peerDone = CloseChoice.Graceful(LIMIT, DrainUntil.PeerDone)
        val cut = lifeWith(peerDone)
        cut.close(peerDone, BY_LOCAL, Nanos(0L))
        cut.flushStep(Nanos(1L)) { false }
        assertIs<Life.Flushing>(cut.view(), "waiting for the peer")
        cut.close(CloseChoice.Immediate(QuicError.ProcessingFailed), ConnEnd.ServerClosed, Nanos(1L))
        assertSame(Wire.Sending, cut.linger.wire())
        assertEquals(QuicError.ProcessingFailed, api.closeErrors.last(), "the close asked now sends its own error")
        val handed = assertIs<Life.Handed>(cut.view())
        assertIs<ConnEnd.ByLocal>(handed.end, "the end is the first close's")
        assertSame(CloseOutcome.Immediate, handed.outcome)
    }

    @Test
    fun aFlushWaitingForThePeerIsDrainedByThePeersClose() {
        val peerDone = CloseChoice.Graceful(LIMIT, DrainUntil.PeerDone)
        val waiting = lifeWith(peerDone)
        waiting.close(peerDone, BY_LOCAL, Nanos(0L))
        api.peerError = QuicError.NoError
        waiting.drains(Nanos(LINGER))
        assertSame(CloseOutcome.Drained, assertIs<Life.Handed>(waiting.view()).outcome)
        assertIs<Wire.Silent>(waiting.linger.wire(), "the ids stay through the drain")
    }

    @Test
    fun aFlushWaitingForAcknowledgementThatThePeersCloseEndsIsNotDrained() {
        val graceful = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        graceful.close(GRACEFUL, BY_LOCAL, Nanos(0L))
        api.peerError = QuicError.ApplicationError(2)
        graceful.drains(Nanos(LINGER))
        // quiche then reports everything acknowledged: our close was never sent, so the flush did not drain.
        api.streamDataUnacknowledged = false
        graceful.flushStep(Nanos(1L)) { false }
        val outcome = assertIs<CloseOutcome.EndedFirst>(assertIs<Life.Handed>(graceful.view()).outcome)
        assertEquals(QuicAppErrorCode(2), assertIs<ConnEnd.ByPeerApplication>(outcome.end).code)
        assertEquals(emptyList(), api.closeErrors, "nothing of ours goes to a draining quiche")
        assertIs<Wire.Silent>(graceful.linger.wire())
        assertIs<CloseOutcome.EndedFirst>(assertIs<Ending.First>(graceful.end(BY_LOCAL)).outcome)
        assertIs<Life.Lingering>(graceful.view(), "the ids stay through the drain, not released at once")
    }

    @Test
    fun theClosePointIsToldOnceWithTheEndItsCloseAsked() {
        val graceful = lifeWith(GRACEFUL)
        graceful.close(GRACEFUL, BY_LOCAL, Nanos(0L))
        graceful.close(CloseChoice.Immediate(QuicError.ApplicationError(1)), ConnEnd.ServerClosed, Nanos(1L))
        assertEquals(listOf<ConnEnd>(BY_LOCAL), points)
    }

    @Test
    fun aFlushOffersItsLimitAsTheNextWake() {
        val graceful = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        graceful.close(GRACEFUL, BY_LOCAL, Nanos(5L))
        val sink = WakeSink()
        graceful.offerWake(sink)
        assertEquals(Nanos(5L + LIMIT), sink.earliest())
    }

    @Test
    fun anEndWhileFlushingHandsQuicheTheCloseSoTheNextServeSendsIt() {
        val flushing = lifeWith(GRACEFUL)
        api.streamDataUnacknowledged = true
        flushing.close(GRACEFUL, BY_LOCAL, Nanos(0L))
        val outcome = assertIs<CloseOutcome.EndedFirst>(assertIs<Ending.First>(flushing.end(ConnEnd.LocalAddressGone)).outcome)
        assertSame(ConnEnd.LocalAddressGone, outcome.end)
        assertSame(ConnEnd.LocalAddressGone, assertIs<Life.Lingering>(flushing.view()).end)
        assertSame(Wire.Sending, flushing.linger.wire())
        assertEquals(listOf<QuicError>(QuicError.NoError), api.closeErrors)
    }

    @Test
    fun aCloseOutLingersAnsweringLateDatagramsAtEachDoublingAndFreesItsCopyAtTheEnd() {
        life.close(NOW, BY_LOCAL, Nanos(0L))
        val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))
        out.storage.putLong(0, CLOSE_BYTES)
        out.commit(CLOSE_LENGTH, 0L, SendTarget.ConnectedPeer)
        life.linger.closeOut(
            out,
            listOf(CloseDatagram(0, CLOSE_LENGTH, SendTarget.ConnectedPeer, SocketTicket.FIRST)),
            Nanos(0L),
            Nanos(LINGER),
            PeerAddress.Validated,
        )
        assertIs<Ending.First>(life.end(ConnEnd.ByLocal(QuicError.NoError)))
        assertIs<Life.Lingering>(life.view(), "the close is out: the connection lingers with its ids")
        out.took(out.pending)

        repeat(LATE) { life.linger.late(CLOSE_LENGTH) }
        assertEquals(Room.Open, life.linger.answer(out, Nanos(0L)))
        // Answers at the 1st, 2nd, 4th and 8th of 10 late datagrams.
        assertEquals(4, out.pending)
        for (n in 0 until out.pending) {
            assertEquals(CLOSE_LENGTH, out.lengthOf(n))
            assertEquals(CLOSE_BYTES, out.storage.longAt(out.offsetOf(n)), "each answer is the close's own datagram")
        }
        assertEquals(LATE.toLong(), counts.lateDatagrams)
        assertEquals(4L, counts.closesResent)

        assertTrue(!life.linger.due(Nanos(LINGER - 1)))
        assertTrue(life.linger.due(Nanos(LINGER)))
        life.settle()
        assertIs<Life.Ended>(life.view())
        assertSame(Wire.Done, life.linger.wire())
    }

    @Test
    fun aLingeringCloseIsRepeatedOneAndTwoProbeTimeoutsAfterItThenNeverAgain() {
        val out = closeOutLingering()
        val sink = WakeSink()
        life.linger.offerWake(sink)
        assertEquals(Nanos(PTO), sink.earliest(), "the first repeat is the next wake")
        val repeats = (0L..LINGER step MS).sumOf { at -> repeatsAt(out, Nanos(at)) }
        assertEquals(2, repeats, "one probe timeout after the close and two, then none")
        assertEquals(2L, counts.closesResent)
        assertTrue(life.linger.due(Nanos(LINGER)), "and none after the linger's end")
    }

    @Test
    fun aLateDatagramEndsTheRepeatsItsAnswerIsTheOnlyCloseSent() {
        val out = closeOutLingering()
        life.linger.late(CLOSE_LENGTH)
        assertEquals(1, repeatsAt(out, Nanos(1L)), "the late datagram is answered")
        val repeats = (2L..LINGER step MS).sumOf { at -> repeatsAt(out, Nanos(at)) }
        assertEquals(0, repeats, "the peer still sends: nothing is repeated unprompted")
    }

    /** A close sent at 0 whose linger is quiche's three probe timeouts; the batch it went out in is emptied. */
    private fun closeOutLingering(): SendBatch {
        life.close(NOW, BY_LOCAL, Nanos(0L))
        val out = SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))
        out.storage.putLong(0, CLOSE_BYTES)
        out.commit(CLOSE_LENGTH, 0L, SendTarget.ConnectedPeer)
        life.linger.closeOut(
            out,
            listOf(CloseDatagram(0, CLOSE_LENGTH, SendTarget.ConnectedPeer, SocketTicket.FIRST)),
            Nanos(0L),
            Nanos(LINGER),
            PeerAddress.Validated,
        )
        life.end(BY_LOCAL)
        out.took(out.pending)
        // The linger's copy of the close is the test's to free, as the end of a connection's linger frees it.
        FixtureGiveBack.register { life.linger.done() }
        return out
    }

    /** The datagrams the linger writes when served at [at]. */
    private fun repeatsAt(
        out: SendBatch,
        at: Nanos,
    ): Int {
        life.linger.repeatDue(at)
        life.linger.answer(out, Nanos(0L))
        val sent = out.pending
        out.took(sent)
        return sent
    }

    private companion object {
        const val MS = 1_000_000L
        const val PTO = 60_000_000L
        const val QUICHE_ERR_DONE = -1
        const val LIMIT = 1_000_000_000L
        const val LINGER = 180_000_000L
        const val CLOSE_LENGTH = 48
        const val CLOSE_BYTES = 0x0102030405060708L
        const val LATE = 10
        const val CRYPTO_FRAME = 0x06L
        const val REFUSED_LIMIT = "164:new unidirectional limit 0 decreases the current limit: 3"
        val NOW = CloseChoice.Immediate(QuicError.NoError)
        val GRACEFUL = CloseChoice.Graceful(LIMIT, DrainUntil.Acknowledged)
        val BY_LOCAL = ConnEnd.ByLocal(QuicError.NoError)
    }
}
