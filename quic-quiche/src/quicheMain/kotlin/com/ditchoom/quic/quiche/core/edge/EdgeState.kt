@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.NetworkAtClose
import com.ditchoom.quic.OwnMigration
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicTransportError
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.quicMigrationOf
import com.ditchoom.quic.quiche.EarlyDataAcceptance
import com.ditchoom.quic.quiche.HandlerStart
import com.ditchoom.quic.quiche.HandshakeRecord
import com.ditchoom.quic.quiche.OfferHold
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.conn.ConnSink
import com.ditchoom.quic.quiche.core.conn.ConnectReport
import com.ditchoom.quic.quiche.core.conn.EarlyReport
import com.ditchoom.quic.quiche.core.conn.HandshakeFacts
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldLend
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.HeldTake
import com.ditchoom.quic.quiche.core.conn.Owed
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.conn.RestedRun
import com.ditchoom.quic.quiche.core.conn.free
import com.ditchoom.quic.quiche.core.conn.isGathered
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.trace.Freed
import com.ditchoom.quic.quiche.trace.LiveTraces
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.record
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.nanoseconds

/** How a connection stands for its callers: open, or ended and how. */
@SingleOwner(owner = "edge/EdgeState.kt")
internal sealed interface EdgeEnd {
    data object Open : EdgeEnd

    /**
     * Ended with [end]; [held] is what it had received that no read returned, [outcome] how a close asked of it went,
     * [handshake] whether its handshake had completed, with what it settled, and [network] what its network was doing
     * as it ended, read once then.
     */
    class Ended(
        val end: ConnEnd,
        val held: HeldReads,
        val outcome: CloseOutcome,
        val handshake: HandshakeFate,
        val network: NetworkAtClose,
    ) : EdgeEnd
}

/** A stream the peer opened, and whether it arrived before the handshake completed. */
internal class PeerStream(
    val id: Long,
    val arrival: Arrival,
)

/**
 * What callers of one connection see: its public state, the streams the peer opened, a server's accepted 0-RTT, a
 * client's session ticket and the end. The connection's [ConnSink]: told inside the connection, it only publishes, and
 * runs no caller code.
 */
@Published
internal class EdgeState(
    /** Where the connection copies the negotiated ALPN; read here once, at establishment. */
    private val alpn: PlatformBuffer,
    private val capture: TraceCapture,
    /** Where a client's ticket is kept for its next connection to the same server, and the check it is won under. */
    private val home: TicketHome,
    /** Where a client's server certificates are kept for its check. */
    private val chain: ChainHome,
    /** What the connection sees of its network, read once as it ends. */
    private val sight: NetworkSight = NetworkSight.Unobserved,
    /** A client's: whether its tickets wait for its check of the server. */
    ticketWait: TicketWait = TicketWait.None,
    /** What the connection's observer is told of it. */
    val watch: EdgeWatch,
    /** What the application reads of whether the peer answers. */
    val answers: PeerAnswers = PeerAnswers.OfAServer,
    /** What this end chose about moving: the part of [QuicMigration][com.ditchoom.quic.QuicMigration] that is known before the handshake. */
    private val own: OwnMigration = OwnMigration.Willing,
    /** What the engine declares it can do about moving. */
    private val engine: MigrationSupport = Quiche.migration,
    /** A server's: whether its handler waits for the verdict on its client's chain. */
    private val hold: OfferHold = OfferHold.Open,
) : ConnSink {
    /** Where the connection stands: open, open with its caller gone ([giveUp]), or over. One cell, so the end and the give-up meet in it. */
    private val standing = AtomicReference<Standing>(Standing.Open)

    private sealed interface Standing {
        data object Open : Standing

        /** The caller gave the connection up: what the end holds for readers has no reader, and goes back at once. */
        data object GivenUp : Standing

        class Over(
            val ended: EdgeEnd.Ended,
        ) : Standing
    }

    override fun wantsTotals(): Boolean = watch.wantsTotals()

    override fun totals(
        received: Long,
        sent: Long,
    ) = watch.totals(received, sent)

    override fun pathChanged(why: PathChange) = watch.pathChanged(why)

    override fun pathFailed(why: PathFailure) = watch.pathFailed(why)

    override fun peerSilent(
        local: PeerKey,
        remote: PeerKey,
        silentFor: Span,
    ) = when (answers) {
        is WatchedAnswers -> {
            answers.silent(local, remote, silentFor)
            watch.peerSilent(silentFor.nanos.nanoseconds)
        }
        is PeerAnswers.NotWatched -> Unit
    }

    override fun peerAnswers() =
        when (answers) {
            is WatchedAnswers -> watch.peerAnswers(answers.answers())
            is PeerAnswers.NotWatched -> Unit
        }

    val state = MutableStateFlow<ConnectionPhase>(ConnectionPhase.Handshaking)

    /** The streams the peer opened, oldest first, by kind. */
    val incoming = IncomingQueues()
    val closed = CompletableDeferred<EdgeEnd.Ended>()

    /** Completed once quiche freed the ended connection, which flushed and closed its qlog and key log ([released]). */
    val freed = Freed()

    /** Whether a close waits for what the connection recorded. */
    val isRecorded: Boolean get() = capture is TraceCapture.On

    /** A server's: whether it accepted the client's 0-RTT before the handshake completed. */
    val earlyData = MutableStateFlow<EarlyDataAcceptance>(EarlyDataAcceptance.None)

    /** What the handshake settled, kept after [state] moves on to Closed for a block that outlives the close. */
    val handshake = MutableStateFlow<HandshakeRecord>(HandshakeRecord.Pending)

    /** A server's: when the handler of this connection starts. */
    val start = MutableStateFlow<HandlerStart>(HandlerStart.NotYet)

    /** A client's: the session ticket its server issued, once the server passed its check. */
    val ticket = MutableStateFlow<QuicSessionTicketState>(QuicSessionTicketState.NotIssued)

    /** A client's: where its tickets wait for the check of its server. */
    private val tickets = TicketGate(ticketWait, ::kept)

    /**
     * What the connection still holds for its readers once it closed: the streams the end held something for, and those
     * whose bytes a read handed its caller, who had not taken them. Settled with the end, before Closed; a stream leaves
     * it once a read of it returned with nothing more owed, or its caller let it go.
     */
    val unread = MutableStateFlow<QuicUnreadAtClose>(QuicUnreadAtClose.ConnectionOpen)

    /** Inside only: the reads that handed their caller bytes it has not taken yet. */
    val handed = HandedReads()

    /** The way to the process's idle read buffers; a connection that ended frees what it hands back. */
    val reads = IdleRead()

    /** The read buffers that kept bytes when the connection ended. */
    val kept = KeptAtEnd()

    fun end(): EdgeEnd =
        when (val now = standing.load()) {
            is Standing.Over -> now.ended
            is Standing.Open, is Standing.GivenUp -> EdgeEnd.Open
        }

    override fun established(report: ConnectReport) {
        val facts = report.facts
        when (val home = chain) {
            is ChainHome.NotKept -> report.chain.free()
            is ChainHome.Kept -> home.chain.keep(report.chain)
        }
        settled(facts)
        publish(ConnectionPhase.Established(facts.alpn, facts.resumption), CrashSite.None)
        when (hold) {
            is OfferHold.Open -> start.value = HandlerStart.Now
            is OfferHold.UntilJudged -> Unit
        }
    }

    override fun earlyData(report: EarlyReport) {
        val alpn = alpnOf(report.alpnLength)
        earlyData.value = EarlyDataAcceptance.Accepted(alpn, report.resumption)
        handshake.value =
            HandshakeRecord.Settled(alpn, report.resumption, report.leaf, report.datagrams, quicMigrationOf(own, engine, report.moves))
        // A judged server takes no early data (it has no ticket to resume with); were it ever told of some, it would wait for its verdict as well.
        when (hold) {
            is OfferHold.Open -> start.value = HandlerStart.Now
            is OfferHold.UntilJudged -> Unit
        }
    }

    /** A server's: its client's chain was judged and passed, so its handler may start, unless the connection ended first. */
    fun clientPassed() {
        start.compareAndSet(HandlerStart.NotYet, HandlerStart.Now)
    }

    override fun incoming(
        stream: QuicStreamId,
        arrival: Arrival,
    ) {
        incoming.offer(PeerStream(stream.id, arrival))
    }

    /**
     * Read with the protocol the handshake negotiated, which is what an offer of it will speak, and kept once the server
     * passed its check ([serverPassed]); kept for the next connection before it is published, so a caller that sees it
     * can reconnect with it kept.
     */
    override fun ticket(
        bytes: NativeBytes,
        length: Int,
    ) {
        val won =
            when (home) {
                is ClientTicketHome -> home.wonUnder()
                is TicketHome.NoneCome -> return
            }
        val protocol =
            when (val now = state.value) {
                is ConnectionPhase.Established -> now.applicationProtocol
                is ConnectionPhase.Handshaking, is ConnectionPhase.Closed -> return
            }
        val serialized = bytes.owner
        serialized.position(0)
        serialized.setLimit(length)
        tickets.issued(QuicSessionTicket.issued(serialized, protocol, won))
    }

    /** A client's: its server passed its check, so its tickets are kept and published. */
    fun serverPassed() = tickets.passed()

    /** A client's: its server was refused, so no ticket of it is kept. */
    fun serverRefused() = tickets.refused()

    private fun kept(issued: QuicSessionTicket) {
        if (home is ClientTicketHome) home.keep(issued)
        ticket.value = QuicSessionTicketState.Issued(issued)
    }

    private fun alpnOf(length: Int): ApplicationProtocol {
        alpn.position(0)
        alpn.setLimit(length)
        return ApplicationProtocol(alpn.readText(length))
    }

    /**
     * The end is published, in [end] and in the public state, before any waiter is woken: closing [incoming] and completing
     * [closed] resume callers, and a resumed caller may run on its own thread at once, so whatever it reads must
     * already say how the connection ended.
     */
    override fun ended(
        end: ConnEnd,
        held: HeldReads,
        outcome: CloseOutcome,
        handshake: HandshakeFate,
    ) {
        val ended = EdgeEnd.Ended(end, held, outcome, handshake, sight.atEnd())
        // Quiche closed it itself (no close was asked): over the peer, when the error is a transport error the peer caused.
        if (end is ConnEnd.ByLocal && outcome is CloseOutcome.NotAsked) {
            val error = end.error
            if (error is QuicTransportError && error !is QuicError.NoError) watch.violated(error.code)
        }
        watch.ended(end)
        when (handshake) {
            is HandshakeFate.Completed -> settled(handshake.facts)
            is HandshakeFate.NotCompleted -> Unit
        }
        val before = standing.exchange(Standing.Over(ended))
        reads.close()
        val inHand = handed.atEnd()
        val unmet = held.owing()
        val handedOut = inHand.streams()
        val owing = unmet + handedOut
        unread.value = if (owing.isEmpty()) QuicUnreadAtClose.AllRead else QuicUnreadAtClose.Unread(owing)
        // A read that met a stream's end between the count and the line above found nothing to leave yet: the stream leaves here.
        for (stream in unmet) if (stream !in handedOut) returned(stream)
        // A caller that took its bytes before the line above found nothing to leave yet: it leaves here.
        inHand.forEachTaken(::returned)
        publish(ConnectionPhase.Closed(end), crashSiteOf(end))
        start.compareAndSet(HandlerStart.NotYet, startAtEnd(handshake))
        wake(ended)
        // A caller that gave the connection up before it ended has no read to wait for: its held bytes go back here.
        if (before is Standing.GivenUp) letGoAll()
    }

    /**
     * Any thread: the caller will not read this connection again (a close without waiting). What the connection holds for
     * readers goes back to the pool once it has ended, or at its end, since no close of the caller's will wait to free it.
     */
    fun giveUp() {
        // Either this lands first and the end sees it and frees, or the end is already over and the free below finds it.
        standing.compareAndSet(Standing.Open, Standing.GivenUp).let { }
        letGoAll()
    }

    /** The connection's close returns once what it recorded has reached its sink and its qlog, handed on beside the loop. */
    override fun released(qlog: Qlog) {
        if (capture is TraceCapture.Off && !qlog.isGathered()) {
            freed.complete()
            return
        }
        LiveTraces.startHandingOn(capture, qlog, freed)
    }

    /**
     * Fails a parked accept and every later one, and returns every waiting `close()`; only after the end is published.
     * [closed] completes first, so whoever the incoming streams' close wakes finds the end already there to await.
     */
    private fun wake(ended: EdgeEnd.Ended) {
        closed.complete(ended)
        incoming.close(closeOf(ended.end, QuicCloseCircumstance.Ended))
    }

    /** Any thread, after the end: what a read of [stream] that needs [need] bytes is lent next, until it is done with it ([heldDone]). */
    fun lend(
        stream: QuicStreamId,
        need: Int,
    ): HeldLend =
        when (val now = end()) {
            is EdgeEnd.Open -> HeldOver.Closed
            is EdgeEnd.Ended ->
                now.held.lend(stream, need).also {
                    when (it) {
                        // Told its end, the stream may owe nothing more, and no bytes come back to say so.
                        is HeldOver.Finished, is HeldOver.Reset, is HeldOver.Closed -> returned(stream)
                        is HeldTake.Bytes, is HeldTake.Busy, is HeldLend.Short -> Unit
                    }
                }
        }

    /** Any thread, after the end: what the end held of [stream] comes behind the bytes [kept], which its reader kept from before. */
    fun behind(
        stream: QuicStreamId,
        kept: RestedRun,
    ) = when (val now = end()) {
        is EdgeEnd.Open -> Unit
        is EdgeEnd.Ended -> now.held.behind(stream, kept)
    }

    /** Any thread, after the end: how [stream] ended, once every byte of it was read. */
    fun over(stream: QuicStreamId): HeldOver =
        when (val now = end()) {
            is EdgeEnd.Open -> HeldOver.Closed
            is EdgeEnd.Ended -> now.held.over(stream)
        }

    /** Any thread: a read of [stream] returned to its caller; the stream leaves [unread] once it owes nothing more. */
    fun returned(stream: QuicStreamId) {
        val now = end()
        if (now is EdgeEnd.Ended && now.held.owed(stream) == Owed.No) leave(stream)
    }

    /** Any thread: the caller let [stream] go; what was held for it is freed. */
    fun letGo(stream: QuicStreamId) {
        val now = end()
        if (now !is EdgeEnd.Ended) return
        now.held.free(stream)
        leave(stream)
    }

    /** The caller's close: once the connection has ended, the caller is done with it, and what no read took is freed. */
    suspend fun closedByCaller(): EdgeEnd.Ended = closed.await().also { letGoAll() }

    /** Any thread: the caller is done with the ended connection; what it held that no read took is freed. */
    private fun letGoAll() {
        when (val now = end()) {
            is EdgeEnd.Ended -> now.held.freeAll().also { kept.letGoAll() }
            is EdgeEnd.Open -> Unit
        }
    }

    private fun leave(stream: QuicStreamId) =
        unread.update { now -> if (now is QuicUnreadAtClose.Unread && stream in now.streams) now.without(stream) else now }

    /** What the handshake settled is kept: the same facts, from the report or from the end. */
    private fun settled(facts: HandshakeFacts) {
        handshake.value =
            HandshakeRecord.Settled(facts.alpn, facts.resumption, facts.leaf, facts.datagrams, quicMigrationOf(own, engine, facts.moves))
    }

    /** A handler starts for a connection whose handshake completed, whatever ended it after. */
    private fun startAtEnd(handshake: HandshakeFate): HandlerStart =
        when (handshake) {
            // A client whose chain was not judged by the time its connection ended is not served: its connection is not handed to anybody.
            is HandshakeFate.Completed ->
                when (hold) {
                    is OfferHold.Open -> HandlerStart.Now
                    is OfferHold.UntilJudged -> HandlerStart.Never
                }
            is HandshakeFate.NotCompleted -> HandlerStart.Never
        }

    private fun publish(
        now: ConnectionPhase,
        crash: CrashSite,
    ) {
        state.value = now
        capture.record { it.connectionState(now, crash) }
    }
}
