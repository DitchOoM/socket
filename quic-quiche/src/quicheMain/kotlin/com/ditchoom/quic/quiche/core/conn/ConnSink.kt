package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.PeerMigration
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.LeafCert
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** What an established connection reports once: how its handshake went, and what it settled. */
internal class ConnectReport(
    val handshakeNanos: Long,
    val facts: HandshakeFacts,
    /** The peer's certificates, the receiver's to free. */
    val chain: PeerChain,
    val firstSample: RttSample,
    /** The RTT assumed before the first sample. */
    val priorNanos: Long,
    val link: LinkClass,
    /** quiche's PTO expiries during the handshake. */
    val probes: Int,
    val pace: ConnectPace,
)

/**
 * A server accepted the client's 0-RTT before its handshake completed, which had settled the ALPN, the resumption, and
 * the client's [leaf], which the resumed session carries.
 */
internal class EarlyReport(
    val alpnLength: Int,
    val resumption: QuicResumptionOutcome,
    val leaf: LeafCert,
    /** Whether the client's transport parameters, which came in its ClientHello, agree to carry datagrams. */
    val datagrams: Negotiation,
    /** What the client's transport parameters say of moving. */
    val moves: PeerMigration,
)

/** Whether a stream the peer opened arrived before the handshake completed, so what it carries can be a 0-RTT replay. */
internal enum class Arrival { Early, Confirmed }

/** Whether a handshake took as long as its prior and its RTT sample say it should. */
internal sealed interface ConnectPace {
    data object AsExpected : ConnectPace

    class Slow(
        val why: SlowConnect,
    ) : ConnectPace
}

/**
 * Why a handshake was slow: the first sample exceeded three times the prior, a probe was sent, or the handshake took
 * more than three round trips of the sampled RTT.
 */
internal enum class SlowConnect { RttAbovePrior, ProbesNeeded, PeerSlowToAnswer }

/** The one upward notification of a connection. Called inside it, on the thread inside. */
internal interface ConnSink {
    /** The handshake completed; the connection already holds everything it keeps, its spare ids handed out. */
    fun established(report: ConnectReport)

    /** A server accepted the client's 0-RTT; the handshake has not completed. At most once, before [established]. */
    fun earlyData(report: EarlyReport)

    /** The peer opened [stream]. */
    fun incoming(
        stream: QuicStreamId,
        arrival: Arrival,
    )

    /** A client's server issued a session ticket: its [length] serialized bytes at [bytes], valid during the call. Once. */
    fun ticket(
        bytes: NativeBytes,
        length: Int,
    )

    /**
     * The connection ended with [end]; [held] is what it received that no read returned, for the reads after it,
     * [outcome] how a close asked of it went, and [handshake] whether its handshake had completed (then reported).
     */
    fun ended(
        end: ConnEnd,
        held: HeldReads,
        outcome: CloseOutcome,
        handshake: HandshakeFate,
    )

    /**
     * quiche freed the connection, its qlog and key log flushed with it: once, after [ended], on the thread that freed,
     * whatever the free threw; what [qlog] still has to write is the sink's to wait for. It comes as soon as the close is
     * out; the linger and the edge's own frees may follow.
     */
    fun released(qlog: Qlog)

    /** Whether an observer wants the connection's byte totals at its end: [totals] then comes just before [ended]. */
    fun wantsTotals(): Boolean = false

    /** The connection's UDP payload bytes, [received] and [sent], read as it ends. */
    fun totals(
        received: Long,
        sent: Long,
    ) = Unit

    /** A client's: it migrated to a validated path, for [why]. */
    fun pathChanged(why: PathChange) = Unit

    /** A client's: a path it probed failed, for [why]. */
    fun pathFailed(why: PathFailure) = Unit

    /** A client's: its peer has not answered for [silentFor] on the path from [local] to [remote]. Once, until [peerAnswers]. */
    fun peerSilent(
        local: PeerKey,
        remote: PeerKey,
        silentFor: Span,
    ) = Unit

    /** A client's: its peer answers again. */
    fun peerAnswers() = Unit
}
