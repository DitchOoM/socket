package com.ditchoom.quic.quiche.core.life

import com.ditchoom.io.LocalStall
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicTransportError
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.transport.TrustFailure
import kotlin.time.Duration

/** Who can have sent the CONNECTION_CLOSE that ended a connection. */
internal sealed interface CloseSender {
    /** Whoever saw the client's first datagram, or a peer this end checks nothing of. */
    data object Anybody : CloseSender

    /** Only the other end of the handshake, of whom [proof] says whether it is the server the client asked for. */
    class TheHandshakesPeer(
        val proof: ServerProof,
    ) : CloseSender
}

/**
 * How a connection ended. Every failure a caller receives carries one, as a required field; nothing reads
 * `Throwable.cause`. [Thrown] and [SocketFault] live in `udp`, below `life`, because a socket's end is one of these.
 */
internal sealed interface ConnEnd {
    /** The peer's CONNECTION_CLOSE, of one kind or the other. */
    sealed interface ByPeer : ConnEnd

    /**
     * The peer's transport CONNECTION_CLOSE (type 0x1c): its [error], the [frame] it blamed and its [reason] phrase, and who can have
     * [sent] it.
     */
    class ByPeerTransport(
        val error: QuicTransportError,
        val frame: QuicCloseFrameType = QuicCloseFrameType.NotNamed,
        val reason: String = "",
        private val sent: CloseSender = CloseSender.Anybody,
    ) : ByPeer {
        /** Whether it is the word of the server the client checked, as far as that is known now: a check that passes later says so of it too. */
        val known: PeerKnown
            get() =
                when (sent) {
                    is CloseSender.Anybody -> PeerKnown.NotChecked
                    is CloseSender.TheHandshakesPeer -> sent.proof.known()
                }
    }

    /** The peer's application CONNECTION_CLOSE (type 0x1d): its [code] and its [reason] phrase. */
    class ByPeerApplication(
        val code: QuicAppErrorCode,
        val reason: String = "",
    ) : ByPeer

    /** `close()` by the application. */
    class ByLocal(
        val error: QuicError,
    ) : ConnEnd

    /** Quiche timed out; [localStall] is what this process's loop showed when it did. */
    class IdleTimeout(
        val localStall: LocalStall,
    ) : ConnEnd

    class HandshakeTimedOut(
        val progress: HandshakeProgress,
    ) : ConnEnd

    /** A client's deadline passed after [waited] before its handshake sent anything, with [held] still holding it. */
    class NeverSent(
        val waited: Duration,
        val held: QuicPreSendHold,
    ) : ConnEnd

    /** The handshake hit its bound with every datagram refused by the network: nothing was sent. [refusal] is the last. */
    class HandshakeSendRefused(
        val progress: HandshakeProgress,
        val refusal: SendRefusal,
    ) : ConnEnd

    /** A client refused its server's certificate, in the handshake or once it completed, for [refusal]. */
    class ServerCertificateRefused(
        val refusal: TrustFailure,
    ) : ConnEnd

    /** A client's handshake ended at once because the system withholds network access from the app, as [denial] says. */
    class AccessDenied(
        val denial: QuicAccessDenial,
    ) : ConnEnd

    class SocketFailed(
        val fault: SocketFault,
    ) : ConnEnd

    /** Work threw inside this connection. */
    class ProcessingFailed(
        val thrown: Thrown,
    ) : ConnEnd

    /** An `Error` on a caller's thread that was inside the connection. */
    class CallerFailed(
        val thrown: Thrown,
    ) : ConnEnd

    /** Its loop failed, as [loop] says. */
    class LoopFailed(
        val loop: LoopEnd.Failed,
    ) : ConnEnd

    /** Its owner stopped the loop. */
    data object LoopStopped : ConnEnd

    data object ServerClosed : ConnEnd

    /** Its server stopped at the drain bound with this connection's CONNECTION_CLOSE not yet out of the thread inside. */
    data object ServerClosedUnsettled : ConnEnd

    /** quiche closed and named neither side. */
    data object NoErrorRecorded : ConnEnd

    /** Freed before any end was recorded. */
    data object Released : ConnEnd

    /** The idle timeout passed while the network monitor reported no usable network. */
    data object NetworkLost : ConnEnd

    /** The idle timeout passed after a usable network was reported without the local address the connection's socket is bound to. */
    data object LocalAddressGone : ConnEnd

    /**
     * The second socket of a move was lost and quiche would not take the way back to the old one: the connection ended at once, no idle time
     * passed. [LocalAddressGone] is the same loss after the idle time.
     */
    data object NoWayBack : ConnEnd

    /** No path the connection could send on was left: every one it had failed, or none it moved to was validated. */
    data object NoUsablePath : ConnEnd

    /** A client's server rejected its 0-RTT for [reason] and changed what its early bytes relied on ([change]): not replayed. */
    class EarlyDataRejected(
        val reason: QuicEarlyDataRejection,
        val change: QuicEarlyDataChange,
    ) : ConnEnd
}
