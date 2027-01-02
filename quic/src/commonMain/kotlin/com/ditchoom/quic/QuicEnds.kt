package com.ditchoom.quic

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.StackCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.describe
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.evidenceFrom

/**
 * Why a QUIC stream's connection was lost, where [LossKind] has no kind of its own for it. [QuicConnection.life] has
 * what each carries.
 */
object QuicLoss {
    // QUIC or 1 was HandshakeTimeout, now the shared LossKind.HandshakeUnanswered; never reuse the id.

    /**
     * The socket the connection moved to was lost and there was no way back to the old one: the connection ended at once. An idle timeout
     * after the connection's address had left this device is [LossKind.IdleTimeout], as every idle timeout is.
     */
    val LocalAddressGone = LossKind(QUIC or 2)

    /** No path to the peer is left. */
    val NoUsablePath = LossKind(QUIC or 3)
    val SocketFailed = LossKind(QUIC or 4)

    /** The connection ended and recorded no reason. */
    val NoErrorRecorded = LossKind(QUIC or 5)

    /** The system denied the connection network access. */
    val AccessDenied = LossKind(QUIC or 6)

    /** This side refused the server's certificate. */
    val ServerCertificateRefused = LossKind(QUIC or 7)
    val EarlyDataRefused = LossKind(QUIC or 8)

    /** The network refused the handshake's datagrams. */
    val HandshakeSendRefused = LossKind(QUIC or 9)

    // QUIC or 10, 11 and 12 were LoopFailed, ProcessingFailed and CallerFailed: our own code threw, now End.Threw holding
    // what it threw; never reuse the ids.

    /** The owner of the connection's loop stopped it. */
    val LoopStopped = LossKind(QUIC or 13)

    /** The server closed before the close it owed this connection was sent. */
    val ServerClosedUnsettled = LossKind(QUIC or 14)

    /** The connect gave up before it sent anything. */
    val NeverSent = LossKind(QUIC or 15)

    /** The QUIC stack refused to read a stream that was open. */
    val ReadRefused = LossKind(QUIC or 16)

    private const val QUIC = 0x9000_0
}

/** The [error] a side closed the connection with; an application's own code is a [QuicAppErrorCode] instead. */
class QuicErrorCode internal constructor(
    val error: QuicError,
) : StackCode {
    override val wire: Long get() = error.code
    override val name: String get() = error.describe()

    /** A server that takes no more connections says so (`CONNECTION_REFUSED`); any other close is no connection. */
    override val kind: FailureKind get() = if (error is QuicError.ConnectionRefused) FailureKind.busy else FailureKind.noConnection

    override fun equals(other: Any?): Boolean = other is QuicErrorCode && other.error == error

    override fun hashCode(): Int = error.hashCode()

    override fun toString(): String = describe()
}

/** This end in the words every transport uses: what [QuicConnection.awaitEnd] answers, and how a stream ends when its connection ended so. */
fun QuicConnectionEnd.asEnd(): End =
    when (this) {
        is QuicConnectionEnd.Closed.ByPeer.App -> End.PeerClosed(code, PeerReason.of(reason))
        is QuicConnectionEnd.Closed.ByPeer.Protocol -> End.PeerClosed(QuicErrorCode(error), PeerReason.of(reason))
        is QuicConnectionEnd.Closed.ByUs.App -> End.WeClosed(error.endCode())
        QuicConnectionEnd.Closed.ByUs.Released -> End.WeClosed(EndCode.None)
        is QuicConnectionEnd.Closed.ByUs.ServerStopped ->
            when (notice) {
                QuicCloseNotice.Sent -> End.WeClosed(EndCode.None)
                QuicCloseNotice.NotSent -> End.Lost(QuicLoss.ServerClosedUnsettled)
            }
        // Nothing came for the idle time is one event, whatever the platform had said of the network: QuicConnection.life has the rest.
        is QuicConnectionEnd.TimedOut.Idle, QuicConnectionEnd.Network.Gone.NoNetwork -> End.Lost(LossKind.IdleTimeout)
        is QuicConnectionEnd.Network.Gone.AddressGone ->
            when (ended) {
                QuicEndedAfter.IdleTime -> End.Lost(LossKind.IdleTimeout)
                // Nothing waited here: the way back from a lost second socket was refused at once.
                QuicEndedAfter.NoWayBack -> End.Lost(QuicLoss.LocalAddressGone)
            }
        is QuicConnectionEnd.TimedOut.Handshake -> End.Lost(LossKind.HandshakeUnanswered)
        QuicConnectionEnd.Network.Gone.NoPathLeft -> End.Lost(QuicLoss.NoUsablePath)
        is QuicConnectionEnd.Network.SocketFailed -> End.Lost(QuicLoss.SocketFailed)
        QuicConnectionEnd.Network.Unexplained -> End.Lost(QuicLoss.NoErrorRecorded)
        is QuicConnectionEnd.Refused.BySystem.NoPermission -> End.Lost(QuicLoss.AccessDenied)
        is QuicConnectionEnd.Refused.Certificate.Theirs -> End.Lost(QuicLoss.ServerCertificateRefused)
        is QuicConnectionEnd.Refused.Certificate.Ours -> clientCertificateRefused()
        is QuicConnectionEnd.Refused.EarlyData -> End.Lost(QuicLoss.EarlyDataRefused)
        is QuicConnectionEnd.Refused.BySystem.NothingSent -> End.Lost(QuicLoss.HandshakeSendRefused)
        // Our own code threw: a bug, never a network loss.
        is QuicConnectionEnd.Crashed -> End.Threw(cause)
        QuicConnectionEnd.Closed.ByUs.LoopStopped -> End.Lost(QuicLoss.LoopStopped)
        is QuicConnectionEnd.TimedOut.NeverSent -> End.Lost(QuicLoss.NeverSent)
    }

private fun QuicError.endCode(): WireCode =
    if (this is QuicError.ApplicationError) QuicAppErrorCode(applicationCode) else QuicErrorCode(this)

/**
 * What a server that passed our check and refused our certificate comes to, in a dial and on an open connection alike: the end TCP gives an
 * open link for the same alert.
 */
internal fun QuicConnectionEnd.Refused.Certificate.Ours.clientCertificateRefused(): End.Lost =
    TlsLoss.endedBy(alert.evidenceFrom(PeerProof.Made))

/** How a stream's reads ended, as the verbs answer it. */
@InternalQuicApi fun ScopedRead.End.asEnd(): End =
    when (this) {
        ScopedRead.End.PeerFinished -> End.PeerFinished
        is ScopedRead.End.PeerReset -> End.PeerReset(code)
        is ScopedRead.End.ConnectionEnded -> end.asEnd()
    }
