package com.ditchoom.quic

import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TrustFailure
import kotlin.time.Duration

/**
 * How a connection ended, exhaustively, grouped by who or what ended it: [ByASide], [TimedOut], [Network], [Refused],
 * [OurFailure] or [Lifecycle]. The connection reports exactly one of these, and [QuicCloseException.end] carries it.
 * A `when` branches on a group (`is QuicConnectionEnd.Network`) or on a case.
 */
sealed interface QuicConnectionEnd {
    /** One side closed the connection with a CONNECTION_CLOSE: this one, or the peer. */
    sealed interface ByASide : QuicConnectionEnd {
        /** The application closed the connection with [error]. */
        @Value
        class ByLocal(
            val error: QuicError,
        ) : ByASide

        /**
         * The peer closed the connection with an application error (CONNECTION_CLOSE type 0x1d): [code], and said
         * [reason], as [ByPeerTransport.reason] does. An application close blames no frame.
         */
        @Value
        class ByPeerApplication(
            val code: QuicAppErrorCode,
            val reason: String = "",
        ) : ByASide

        /**
         * The peer closed the connection with a transport error (CONNECTION_CLOSE type 0x1c): [error], blaming [frame],
         * and said [reason]: its reason phrase (RFC 9000 §19.19), decoded as UTF-8, empty when it sent none.
         */
        @Value
        class ByPeerTransport(
            val error: QuicTransportError,
            val frame: QuicCloseFrameType = QuicCloseFrameType.NotNamed,
            val reason: String = "",
        ) : ByASide
    }

    /** A bound passed with the network usable. */
    sealed interface TimedOut : QuicConnectionEnd {
        /**
         * The idle timeout passed with the network usable; [localStall] says whether this process stalled around it,
         * so a connection a stalled loop let lapse is told from one the network went quiet on. Match with `is`: this is
         * a class, and `== TimedOut.Idle` is never true.
         */
        @Value
        class Idle(
            val localStall: LocalStall,
        ) : TimedOut

        /** The handshake did not complete within its bound; [progress] says what it had reached. */
        @Value
        class Handshake(
            val progress: QuicHandshakeProgress,
        ) : TimedOut
    }

    /** The network under the connection went away or failed. */
    sealed interface Network : QuicConnectionEnd {
        /**
         * The idle timeout passed after the platform last reported no usable network, or the loss of the network a pinned
         * connection is pinned to, and no datagram arrived since. The report alone never ends a connection: it is a hint
         * that makes the connection probe, and the connection lived until its idle timeout.
         */
        data object Lost : Network

        /**
         * The idle timeout passed after the platform last reported a usable network without the local address the
         * connection's socket is bound to, which the connection could not or did not follow, and no datagram arrived since.
         * The report alone never ends a connection.
         */
        data object LocalAddressGone : Network

        /**
         * The socket the connection moved to was lost and the QUIC stack would not take the way back to the old one: the connection ended
         * at once, with no idle time passed. A stream's [com.ditchoom.outcome.End] says [QuicLoss.LocalAddressGone].
         */
        data object NoWayBack : Network

        /** No path the connection could send on was left. */
        data object NoUsablePath : Network

        /** The connection's UDP socket failed as [fault] says. */
        @Value
        class SocketFailed(
            val fault: QuicSocketFault,
        ) : Network

        /**
         * The QUIC stack closed the connection and recorded no error, no peer close and no timeout: a stateless reset
         * from the peer (RFC 9000 §10.3), or its active path failing with no other to move to. After nothing came for the
         * idle time it is [TimedOut.Idle]: the peer had timed out first.
         */
        data object NoErrorRecorded : Network
    }

    /** Something the connection needed was refused: by the operating system, the peer, or this side's checks. */
    sealed interface Refused : QuicConnectionEnd {
        /**
         * The handshake ended before its bound because the operating system withholds network access from this app:
         * [denial] says which access, how that is known, and its remedy.
         */
        @Value
        class AccessDenied(
            val denial: QuicAccessDenial,
        ) : Refused

        /**
         * The client refused the server's certificate once the handshake completed, for [refusal]: the connection was
         * never handed over, and the server was told with the TLS alert the refusal calls for
         * (`bad_certificate`, or `certificate_unknown` for the trust store).
         */
        @Value
        class ServerCertificate(
            val refusal: TrustFailure,
        ) : Refused

        /**
         * The server, checked and known, closed the open connection with TLS [alert]: it refuses the client's certificate, or that it has
         * none, with [reason] as its words. A server says so only after its handshake with the client completed, so the connect had
         * returned; the next connection ends the same way until the certificate changes.
         */
        @Value
        class ClientCertificate
            @InternalQuicApi
            constructor(
                val alert: TlsAlert,
                val reason: String,
            ) : Refused

        /**
         * The server rejected the client's 0-RTT for [reason] and changed what the early bytes relied on, as [change]
         * says: nothing written in the [QuicResumption.ResumeWithEarlyData] block reached the server, and the client
         * ended the connection rather than replay it (RFC 9001 §4.6.2). Connect again; the block runs again on that
         * connection.
         */
        @Value
        class EarlyData(
            val reason: QuicEarlyDataRejection,
            val change: QuicEarlyDataChange,
        ) : Refused

        /**
         * The handshake did not complete within its bound, and the network refused every datagram it was handed:
         * nothing was sent, as distinct from [TimedOut.Handshake], where the peer was sent to and never answered.
         * [refusal] is the last refusal.
         */
        @Value
        class HandshakeSend(
            val progress: QuicHandshakeProgress,
            val refusal: QuicSendRefusal,
        ) : Refused
    }

    /** This library failed, or its owner stopped it. */
    sealed interface OurFailure : QuicConnectionEnd {
        /** The connection's loop thread threw [thrown]. */
        @Value
        class Loop(
            val thrown: Throwable,
        ) : OurFailure

        /** A caller's thread that was inside the connection threw [thrown]. */
        @Value
        class Caller(
            val thrown: Throwable,
        ) : OurFailure

        /** Work inside the connection threw [thrown]. */
        @Value
        class Processing(
            val thrown: Throwable,
        ) : OurFailure

        /** The owner of the connection's loop stopped it. */
        data object LoopStopped : OurFailure
    }

    /** The connection's own lifecycle ended it: freed, its server stopped, or its connect never sent. */
    sealed interface Lifecycle : QuicConnectionEnd {
        /** The connection was freed before any end was recorded. */
        data object Released : Lifecycle

        /** The connection's server stopped, and the connection's CONNECTION_CLOSE was sent. */
        data object ServerClosed : Lifecycle

        /** The connection's server stopped at its drain bound before the connection's CONNECTION_CLOSE was sent. */
        data object ServerClosedUnsettled : Lifecycle

        /**
         * The connect's deadline passed before its handshake sent anything: no packet left for the peer, as distinct
         * from [TimedOut.Handshake], where the first Initial was sent and the handshake ran out of time. [waited] is how
         * long the connect waited in all, and [held] the step that still held it.
         */
        @Value
        class NeverSent(
            val waited: Duration,
            val held: QuicPreSendHold,
        ) : Lifecycle
    }
}

/** The frame a peer's CONNECTION_CLOSE blamed (RFC 9000 §19.19). */
sealed interface QuicCloseFrameType {
    /** A transport close (type 0x1c) names 0 when it blames no frame. */
    data object NotNamed : QuicCloseFrameType

    /** A transport close (type 0x1c) blamed a frame of [type]: 0x06, CRYPTO, for something in the handshake. */
    @Value
    class Named(
        val type: Long,
    ) : QuicCloseFrameType
}

/**
 * The protocol error this end carries, for callers that want the *why* without the *who*: [QuicError.NoError] for an
 * end that names none. Lossy by construction; match on the end to tell ends apart.
 */
val QuicConnectionEnd.quicError: QuicError
    get() =
        when (this) {
            is QuicConnectionEnd.ByASide.ByPeerTransport -> error
            is QuicConnectionEnd.ByASide.ByPeerApplication -> QuicError.ApplicationError(code.value)
            is QuicConnectionEnd.ByASide.ByLocal -> error
            is QuicConnectionEnd.TimedOut.Idle -> QuicError.IdleTimeout
            is QuicConnectionEnd.TimedOut.Handshake -> QuicError.HandshakeTimeout(progress.waited)
            is QuicConnectionEnd.Refused.HandshakeSend -> QuicError.HandshakeTimeout(progress.waited)
            is QuicConnectionEnd.Refused.ServerCertificate -> QuicError.CryptoError(refusal.tlsAlert)
            is QuicConnectionEnd.Refused.ClientCertificate -> QuicError.CryptoError(alert.number)
            is QuicConnectionEnd.Lifecycle.NeverSent -> QuicError.NeverSent(waited, held)
            is QuicConnectionEnd.OurFailure.Processing -> QuicError.ProcessingFailed
            is QuicConnectionEnd.Lifecycle.ServerClosedUnsettled -> QuicError.ServerStoppedBeforeCloseSent
            is QuicConnectionEnd.Network.NoUsablePath -> QuicError.NoViablePath
            is QuicConnectionEnd.Lifecycle.ServerClosed, is QuicConnectionEnd.Refused.EarlyData,
            is QuicConnectionEnd.Refused.AccessDenied, is QuicConnectionEnd.Network.SocketFailed,
            is QuicConnectionEnd.OurFailure.Caller, is QuicConnectionEnd.OurFailure.Loop,
            is QuicConnectionEnd.OurFailure.LoopStopped, is QuicConnectionEnd.Network.NoErrorRecorded,
            is QuicConnectionEnd.Lifecycle.Released, is QuicConnectionEnd.Network.Lost,
            is QuicConnectionEnd.Network.LocalAddressGone, is QuicConnectionEnd.Network.NoWayBack,
            -> QuicError.NoError
        }

/**
 * A rendering of an end for a log line or a failure bundle, its group first, with everything the end carries:
 * `peer: transport ProtocolViolation (0xa), frame CRYPTO (0x6), reason "bad"`, `peer: application 0x10c, no reason`,
 * `local: …`, `network: Lost`. The trace recorder writes the same for a closed connection. Never a parse target.
 */
fun QuicConnectionEnd.describe(): String =
    when (this) {
        is QuicConnectionEnd.ByASide.ByPeerTransport -> "peer: transport ${error.describe()}, ${frame.describe()}, ${reasonOf(reason)}"
        is QuicConnectionEnd.ByASide.ByPeerApplication -> "peer: application $code, ${reasonOf(reason)}"
        is QuicConnectionEnd.ByASide.ByLocal -> "local: ${error.describe()}"
        is QuicConnectionEnd.TimedOut -> "timed out: $this"
        is QuicConnectionEnd.Network -> "network: $this"
        is QuicConnectionEnd.Refused -> "refused: $this"
        is QuicConnectionEnd.OurFailure -> "our failure: $this"
        is QuicConnectionEnd.Lifecycle -> "lifecycle: $this"
    }

/** The blamed frame for a log line: `frame CRYPTO (0x6)`, `frame 0x99`, or `no frame named`. */
private fun QuicCloseFrameType.describe(): String =
    when (this) {
        is QuicCloseFrameType.NotNamed -> "no frame named"
        is QuicCloseFrameType.Named ->
            when (val name = frameNameOf(type)) {
                null -> "frame 0x${type.toString(16)}"
                else -> "frame $name (0x${type.toString(16)})"
            }
    }

/** RFC 9000 §19 and RFC 9221's frame type names. */
private fun frameNameOf(type: Long): String? =
    when (type) {
        0x00L -> "PADDING"
        0x01L -> "PING"
        0x02L, 0x03L -> "ACK"
        0x04L -> "RESET_STREAM"
        0x05L -> "STOP_SENDING"
        0x06L -> "CRYPTO"
        0x07L -> "NEW_TOKEN"
        in 0x08L..0x0fL -> "STREAM"
        0x10L -> "MAX_DATA"
        0x11L -> "MAX_STREAM_DATA"
        0x12L, 0x13L -> "MAX_STREAMS"
        0x14L -> "DATA_BLOCKED"
        0x15L -> "STREAM_DATA_BLOCKED"
        0x16L, 0x17L -> "STREAMS_BLOCKED"
        0x18L -> "NEW_CONNECTION_ID"
        0x19L -> "RETIRE_CONNECTION_ID"
        0x1aL -> "PATH_CHALLENGE"
        0x1bL -> "PATH_RESPONSE"
        0x1cL, 0x1dL -> "CONNECTION_CLOSE"
        0x1eL -> "HANDSHAKE_DONE"
        0x30L, 0x31L -> "DATAGRAM"
        else -> null
    }

/** A peer's reason phrase for a log line: quoted, its quotes and control characters escaped, or `no reason`. */
private fun reasonOf(reason: String): String =
    if (reason.isEmpty()) {
        "no reason"
    } else {
        buildString {
            append("reason \"")
            for (c in reason) {
                when {
                    c == '"' || c == '\\' -> append('\\').append(c)
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> append(c)
                }
            }
            append('"')
        }
    }

/**
 * What a handshake that hit its bound had reached: how long it [waited], its [firstSample] of round-trip time,
 * the [prior] round-trip estimate it started from on a [link], the [probes] it sent, and whether the peer answered.
 */
data class QuicHandshakeProgress(
    val waited: Duration,
    val firstSample: QuicRttSample,
    val prior: Duration,
    val link: LinkClass,
    val probes: Int,
    val reached: QuicHandshakeReached,
)

/** A round-trip sample, or none. */
sealed interface QuicRttSample {
    /** No acknowledgement has produced a sample. */
    data object None : QuicRttSample

    @Value
    class Sampled(
        val rtt: Duration,
    ) : QuicRttSample
}

/** The step of a connect that still held it, nothing sent, when its deadline passed. */
sealed interface QuicPreSendHold {
    /** The peer's name had not resolved. */
    data object ResolvingName : QuicPreSendHold

    /** The config's [com.ditchoom.transport.DialCheck] had not answered. */
    data object CheckingAddress : QuicPreSendHold

    /** The application's trace factory had not returned. */
    data object TraceFactory : QuicPreSendHold

    /** The platform's socket to the peer had not opened. */
    data object OpeningSocket : QuicPreSendHold

    /** The setup lane, which sets up one connect at a time, still held the connect; [queued] is how long it waited its turn. */
    sealed interface SetupLane : QuicPreSendHold {
        val queued: Duration
    }

    /** The lane never took the connect: it queued for [queued] behind other connects' setups. */
    @Value
    class SetupQueued(
        override val queued: Duration,
    ) : SetupLane

    /** The lane took the connect after it queued for [queued], and the connect's own setup had not finished. */
    @Value
    class InSetup(
        override val queued: Duration,
    ) : SetupLane
}

/** Whether anything came back from the peer during a handshake. */
enum class QuicHandshakeReached { NothingReceived, PeerAnswered }

/** Why the network refused a datagram. */
sealed interface QuicSendRefusal {
    /** The datagram was larger than the path allows. */
    data object MessageTooLarge : QuicSendRefusal

    data object NetworkUnreachable : QuicSendRefusal

    data object HostUnreachable : QuicSendRefusal

    data object PortUnreachable : QuicSendRefusal

    data object NoBufferSpace : QuicSendRefusal

    /** The operating system denied the send, as a firewall or local-network privacy does. */
    data object PermissionDenied : QuicSendRefusal

    /** An error the library does not name; [thrown] is the platform's own. */
    @Value
    class Unnamed(
        val thrown: Throwable,
    ) : QuicSendRefusal
}

/** How a connection's UDP socket failed. */
sealed interface QuicSocketFault {
    /** The socket was closed under the connection. */
    data object Closed : QuicSocketFault

    /** The socket reported closed after an error the library does not name; [thrown] is that error. */
    @Value
    class Unnamed(
        val thrown: Throwable,
    ) : QuicSocketFault

    /** The network changed and no socket could be opened again on the same local address and port. */
    @Value
    class ReopenRefused(
        val thrown: Throwable,
    ) : QuicSocketFault

    /** The local address changed and no socket could be opened at the new one. */
    @Value
    class MoveRefused(
        val thrown: Throwable,
    ) : QuicSocketFault

    /** No socket could be opened at the address asked for; [thrown] is why: the address is in use, or not this host's. */
    @Value
    class OpenRefused(
        val thrown: Throwable,
    ) : QuicSocketFault

    /**
     * No socket could be opened because no file descriptor was left, as [exhaustion] says (`EMFILE` / `ENFILE`): close
     * connections or raise the process's limit (`ulimit -n`).
     */
    @Value
    class DescriptorsExhausted(
        val exhaustion: DescriptorExhaustion,
    ) : QuicSocketFault {
        override fun toString(): String = "DescriptorsExhausted(${exhaustion.description})"
    }
}
