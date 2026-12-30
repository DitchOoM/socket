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
 * How a connection ended, exhaustively, grouped by what an app does about it: [Closed], [TimedOut], [Network], [Refused] or [Crashed].
 * The connection reports exactly one of these. A `when` branches on a group (`is QuicConnectionEnd.Network`), on a group inside it
 * (`is QuicConnectionEnd.Network.Gone`) or on one detail.
 *
 * The groups are closed for good. A new detail under a group may come in any version, and the release notes name it: a library, which is
 * not compiled again with the app that uses it, matches groups or keeps an `else`.
 */
sealed interface QuicConnectionEnd {
    /** The connection was closed on purpose, by this side or by the peer. */
    sealed interface Closed : QuicConnectionEnd {
        /** This side closed it. */
        sealed interface ByUs : Closed {
            /** The app closed the connection with [error]. */
            @Value
            class App(
                val error: QuicError,
            ) : ByUs

            /** The connection's server stopped; [notice] says whether the peer was told. */
            @Value
            class ServerStopped(
                val notice: QuicCloseNotice,
            ) : ByUs

            /** The owner of the connection's loop stopped it. */
            data object LoopStopped : ByUs

            /** The connection was freed before any end was recorded. */
            data object Released : ByUs
        }

        /** The peer closed it. */
        sealed interface ByPeer : Closed {
            /**
             * The peer's app closed the connection (CONNECTION_CLOSE type 0x1d) with [code], and said [reason], as [Protocol.reason] does.
             * Such a close blames no frame.
             */
            @Value
            class App(
                val code: QuicAppErrorCode,
                val reason: String = "",
            ) : ByPeer

            /**
             * The peer's QUIC stack closed the connection (CONNECTION_CLOSE type 0x1c) with [error], blaming [frame], and said [reason]:
             * its reason phrase (RFC 9000 §19.19), decoded as UTF-8, empty when it sent none.
             */
            @Value
            class Protocol(
                val error: QuicTransportError,
                val frame: QuicCloseFrameType = QuicCloseFrameType.NotNamed,
                val reason: String = "",
            ) : ByPeer
        }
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

        /**
         * The connect's deadline passed before its handshake sent anything: no packet left for the peer, as distinct
         * from [Handshake], where the first Initial was sent and the handshake ran out of time. [waited] is how
         * long the connect waited in all, and [held] the step that still held it.
         */
        @Value
        class NeverSent(
            val waited: Duration,
            val held: QuicPreSendHold,
        ) : TimedOut
    }

    /** The network under the connection went away or failed. */
    sealed interface Network : QuicConnectionEnd {
        /** What the connection was sending on is gone. */
        sealed interface Gone : Network {
            /**
             * The idle timeout passed after the platform last reported no usable network, or the loss of the network a pinned
             * connection is pinned to, and no datagram arrived since. The report alone never ends a connection: it is a hint
             * that makes the connection probe, and the connection lived until its idle timeout.
             */
            data object NoNetwork : Gone

            /**
             * The local address the connection's socket is bound to left this device, and the connection could not or did not follow. The
             * platform's report of it alone never ends a connection; [ended] says what did.
             */
            @Value
            class AddressGone(
                val ended: QuicEndedAfter,
            ) : Gone

            /** No path the connection could send on was left. */
            data object NoPathLeft : Gone
        }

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
        data object Unexplained : Network
    }

    /** Something the connection needed was refused: a certificate, by the operating system, or early data. */
    sealed interface Refused : QuicConnectionEnd {
        /** One side refused the other's certificate. */
        sealed interface Certificate : Refused {
            /**
             * This client refused the server's certificate once the handshake completed, for [refusal]: the connection was
             * never handed over, and the server was told with the TLS alert the refusal calls for
             * (`bad_certificate`, or `certificate_unknown` for the trust store).
             */
            @Value
            class Theirs(
                val refusal: TrustFailure,
            ) : Certificate

            /**
             * The server, checked and known, closed the open connection with TLS [alert]: it refuses this client's certificate, or that it
             * has none, with [reason] as its words. A server says so only after its handshake with the client completed, so the
             * connect hands the connection over, open or already ended so; the next connection ends the same way until the certificate changes.
             */
            @Value
            class Ours
                @InternalQuicApi
                constructor(
                    val alert: TlsAlert,
                    val reason: String,
                ) : Certificate
        }

        /** This device's system, or the network next to it, let nothing out. */
        sealed interface BySystem : Refused {
            /**
             * The handshake ended before its bound because the operating system withholds network access from this app:
             * [denial] says which access, how that is known, and its remedy.
             */
            @Value
            class NoPermission(
                val denial: QuicAccessDenial,
            ) : BySystem

            /**
             * The handshake did not complete within its bound, and every datagram it handed over was refused:
             * nothing was sent, as distinct from [TimedOut.Handshake], where the peer was sent to and never answered.
             * [refusal] is the last refusal.
             */
            @Value
            class NothingSent(
                val progress: QuicHandshakeProgress,
                val refusal: QuicSendRefusal,
            ) : BySystem
        }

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
    }

    /**
     * [cause] was thrown inside this library: a defect of ours, or of the app's code that runs inside the connection, such as its buffer
     * factory. Report it. The connection's trace and flight recording say where it was thrown.
     */
    @Value
    class Crashed(
        val cause: Throwable,
    ) : QuicConnectionEnd
}

/** Whether the CONNECTION_CLOSE of a connection whose server stopped was sent. */
enum class QuicCloseNotice {
    Sent,

    /** The server's drain bound passed first: the peer learns of the end from its own idle timeout. */
    NotSent,
}

/** What ended a connection whose local address had gone. */
enum class QuicEndedAfter {
    /** Nothing arrived any more, and the idle timeout passed. */
    IdleTime,

    /** The socket the connection had moved to was lost and there was no way back to the old one: it ended at once, with no idle time passed. */
    NoWayBack,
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
 * end that names none, as a timeout or a lost network does. Lossy by construction; match on the end to tell ends apart.
 */
val QuicConnectionEnd.quicError: QuicError
    get() =
        when (this) {
            is QuicConnectionEnd.Closed.ByPeer.Protocol -> error
            is QuicConnectionEnd.Closed.ByPeer.App -> QuicError.ApplicationError(code.value)
            is QuicConnectionEnd.Closed.ByUs.App -> error
            is QuicConnectionEnd.Refused.Certificate.Theirs -> QuicError.CryptoError(refusal.tlsAlert)
            is QuicConnectionEnd.Refused.Certificate.Ours -> QuicError.CryptoError(alert.number)
            is QuicConnectionEnd.Network.Gone.NoPathLeft -> QuicError.NoViablePath
            is QuicConnectionEnd.Crashed -> QuicError.ProcessingFailed
            is QuicConnectionEnd.Closed.ByUs.ServerStopped, is QuicConnectionEnd.Closed.ByUs.LoopStopped,
            is QuicConnectionEnd.Closed.ByUs.Released, is QuicConnectionEnd.TimedOut,
            is QuicConnectionEnd.Network.Gone.NoNetwork, is QuicConnectionEnd.Network.Gone.AddressGone,
            is QuicConnectionEnd.Network.SocketFailed, is QuicConnectionEnd.Network.Unexplained,
            is QuicConnectionEnd.Refused.BySystem, is QuicConnectionEnd.Refused.EarlyData,
            -> QuicError.NoError
        }

/**
 * A rendering of an end for a log line or a failure bundle, its group first, with everything the end carries:
 * `peer: transport ProtocolViolation (0xa), frame CRYPTO (0x6), reason "bad"`, `peer: application 0x10c, no reason`,
 * `local: …`, `network: NoNetwork`. The trace recorder writes the same for a closed connection. Never a parse target.
 */
fun QuicConnectionEnd.describe(): String =
    when (this) {
        is QuicConnectionEnd.Closed.ByPeer.Protocol -> "peer: transport ${error.describe()}, ${frame.describe()}, ${reasonOf(reason)}"
        is QuicConnectionEnd.Closed.ByPeer.App -> "peer: application $code, ${reasonOf(reason)}"
        is QuicConnectionEnd.Closed.ByUs.App -> "local: ${error.describe()}"
        is QuicConnectionEnd.Closed.ByUs -> "closed: $this"
        is QuicConnectionEnd.TimedOut -> "timed out: $this"
        is QuicConnectionEnd.Network -> "network: $this"
        is QuicConnectionEnd.Refused -> "refused: $this"
        is QuicConnectionEnd.Crashed -> "crashed: $cause"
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
@Value
class QuicHandshakeProgress
    @InternalQuicApi
    constructor(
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
