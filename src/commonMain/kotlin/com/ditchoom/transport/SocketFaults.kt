package com.ditchoom.transport

import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.FailureFacts.Cause
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/** What a socket was doing when a fault ended it. */
enum class SocketOperation(
    internal val phrase: String,
) {
    Connect("connect"),
    Accept("accept"),
    Read("read"),
    Write("write"),
    Listen("listen"),
    Shutdown("shutdown"),
    Open("open"),
}

/** The state a failure of [this] call leaves: the open phases never opened, an accept leaves the listener usable, the rest ended the link. */
internal fun SocketOperation.stateAtFailure(): FailureFacts.State =
    when (this) {
        SocketOperation.Connect, SocketOperation.Listen, SocketOperation.Open -> TransportStates.neverOpened
        SocketOperation.Accept -> TransportStates.usableNotSent
        SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown -> TransportStates.endedSentNoAck
    }

/**
 * Why a connection closed locally or by the platform: the leaves of [TransportFailure.Closed] that name no peer behavior. The message is
 * derived from the leaf on demand, so nothing is built on the throw path.
 */
sealed interface ClosedFault : TransportFailure.Closed {
    /** The socket was closed (by this side) before the call was admitted. */
    data object Closed : ClosedFault {
        override val description: String get() = "Socket is closed"
        override val state: FailureFacts.State get() = TransportStates.endedNotSent
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A write after this side ended its direction with `closeWrite` (a FIN): reads go on, writes are over. A write answers `End.WeFinished`. */
    data object WriteFinished : ClosedFault {
        override val description: String get() = "This side already ended its direction"
        override val state: FailureFacts.State get() = TransportStates.endedNotSent
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The socket closed while a [operation] was in flight. */
    @Value
    class ClosedDuring(
        val operation: SocketOperation,
    ) : ClosedFault {
        override val description: String get() = "Socket closed during ${operation.phrase}"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** Node reported the socket closed after a transmission error. */
    data object ClosedAfterTransmissionError : ClosedFault {
        override val description: String get() = "Socket closed after a transmission error"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Network
        override val retry: Retry get() = Retry.Transient
    }

    /** The socket never connected. */
    data object NotConnected : ClosedFault {
        override val description: String get() = "Socket is not connected"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The loop that owned the socket stopped. */
    data object LoopStopped : ClosedFault {
        override val description: String get() = "The socket's loop stopped"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A write was cancelled with its bytes in flight, so the socket closed. */
    data object WriteCancelledInFlight : ClosedFault {
        override val description: String get() = "A write was cancelled with its bytes in flight: the socket closed"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A read or write answered [failure]. */
    @Value
    class Answered(
        val failure: Failure,
    ) : ClosedFault {
        override val description: String get() = "The operation answered $failure"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Network
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The platform closed the socket and said [detail]. */
    @Value
    class Platform(
        val detail: PlatformDetail,
    ) : ClosedFault {
        override val description: String get() = detail.textOr("Socket closed")
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }
}

/** Why a socket I/O call failed with no more specific area: the leaves of [TransportFailure.Io]. The message is derived on demand. */
sealed interface IoFault : TransportFailure.Io {
    /**
     * The platform failed [site] with [code], a code this library has no row for. The code is kept raw so a field report can name it and a later
     * release can map it; [platform] is the platform's own words, diagnostic only. The cause is not known and the call is not retried as it is.
     * Every unmapped code is counted by the observer.
     */
    @Value
    class Unmapped(
        val site: SocketOperation,
        val code: PlatformCode,
        val platform: PlatformDetail = PlatformDetail.None,
    ) : IoFault {
        override val description: String get() = "Unmapped platform failure during ${site.phrase}: $code" + platform.suffix()
        override val state: FailureFacts.State get() = site.stateAtFailure()
        override val cause: Cause get() = Cause.Unknown
        override val retry: Retry get() = Retry.NotAsIs
    }

    /**
     * The platform refused [operation] with [code] because of how this library called it (a call before the connect finished, a call
     * on a socket in the wrong state, a bad argument to our own call): a defect of the library, not of the network or the caller.
     */
    @Value
    class CallRejected(
        val operation: SocketOperation,
        val code: PlatformCode,
        val platform: PlatformDetail = PlatformDetail.None,
    ) : IoFault {
        override val description: String get() = "The platform rejected the ${operation.phrase} call: $code" + platform.suffix()
        override val state: FailureFacts.State get() = operation.stateAtFailure()
        override val cause: Cause get() = Cause.Defect
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A connect was cancelled before it finished. */
    data object ConnectCancelled : IoFault {
        override val description: String get() = "Connection cancelled"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A send of [size] could not be allocated. */
    @Value
    class SendAllocationFailed(
        val size: ByteCount,
    ) : IoFault {
        override val description: String get() = "Could not allocate a $size send"
        override val state: FailureFacts.State get() = TransportStates.usableNotSent
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }

    /** [attempts] draws from [range] found no free ephemeral port; [last] is why the last draw was refused. */
    @Value
    class NoEphemeralPort(
        val attempts: Int,
        val range: PlatformDetail,
        val last: IoFault,
    ) : IoFault {
        override val description: String
            get() = "No ephemeral port was free after $attempts draws" + range.suffix() + "; the last was refused: " + last.description
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }

    /** The buffer exposes no memory address the kernel could read or write in place. */
    data object BufferNotAddressable : IoFault {
        override val description: String get() = "Buffer has no accessible memory for io_uring"
        override val state: FailureFacts.State get() = TransportStates.usableNotSent
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** [port] could not be listened on: its IPv4 half is unavailable, as [platform] says. */
    @Value
    class PortUnavailable(
        val port: Port,
        val platform: PlatformDetail,
    ) : IoFault {
        override val description: String get() = "Cannot listen on port $port: its IPv4 half is unavailable" + platform.suffix()
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }

    /** [host] is not an address literal of the family asked for. */
    @Value
    class InvalidAddress(
        val host: String,
    ) : IoFault {
        override val description: String get() = "Invalid IP address: $host"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The platform returned no connection object. */
    data object ConnectionNotCreated : IoFault {
        override val description: String get() = "Failed to create the platform connection"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }

    /** The platform returned no configured listener. */
    data object ListenerNotConfigured : IoFault {
        override val description: String get() = "Failed to configure the server listener"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.Transient
    }

    /** A stream failed as [failure] says. */
    @Value
    class StreamFailed(
        val failure: Failure,
    ) : IoFault {
        override val description: String get() = "The stream failed: $failure"
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.NotAsIs
    }
}

/** A step of building a TLS context or session that can fail with no platform text. */
enum class TlsSetupStep(
    internal val phrase: String,
    internal val retry: Retry = Retry.NotAsIs,
) {
    ServerMethod("get the TLS server method"),
    ClientMethod("get the TLS client method"),
    Context("create the SSL context"),
    MinimumVersion("set the lowest TLS version"),
    SslObject("create the SSL object"),
    AlpnOffer("configure the ALPN offer"),
    ClientTrustStore("load the CA certificates that verify clients"),
    SocketAttach("attach the socket to TLS"),
    HostnameVerification("configure hostname verification"),

    // Every thread is held by a trust check whose caller left: threads come back as those checks end.
    HandshakeThread("start a handshake: every thread for them is held by a trust check whose caller left", Retry.Transient),
}

/** The operation a TLS I/O failure interrupted. */
enum class TlsIoPhase(
    internal val phrase: String,
) {
    Read("read"),
    Write("write"),
    Shutdown("shutdown"),
    Wrap("wrap"),
    Unwrap("unwrap"),
    Handshake("handshake"),
}

/** Why TLS failed: the leaves of [TransportFailure.Tls] that come from the TLS stack itself. The message is derived on demand. */
sealed interface TlsFault : TransportFailure.Tls {
    /** The handshake failed and the TLS stack said [detail]: not specifically a certificate rejection. */
    @Value
    class HandshakeFailed(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = detail.textOr("TLS handshake failed")
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.Transient
    }

    /** The peer's certificate failed validation (untrusted, expired, name mismatch...) and the TLS stack said [detail]. */
    @Value
    class CertificateInvalid(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = detail.textOr("Peer certificate validation failed")
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Trust
        override val retry: Retry get() = Retry.NotAsIs
    }

    /**
     * The peer ended the TLS connection with [alert] during [phase]. What trying again promises is the alert's own in that phase
     * ([TlsAlert.retryAfter]), the same on every transport and engine: an unknown CA, an expired certificate or a missing client
     * certificate fail the same way on every try; an internal error of the peer may not. That is the promise for the one call; whether a
     * session dials again is told by what the engine knows of the [peer].
     */
    @Value
    class RefusedByPeer
        @InternalSocketApi
        constructor(
            val alert: TlsAlert,
            val phase: TlsIoPhase,
            internal val peer: PeerProof,
        ) : TlsFault {
            constructor(alert: TlsAlert, phase: TlsIoPhase) : this(alert, phase, PeerProof.None)

            override val description: String get() = "The peer ended the TLS ${phase.phrase} with the alert $alert"
            override val state: FailureFacts.State
                get() = if (phase == TlsIoPhase.Handshake) TransportStates.neverOpened else TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = alert.retryAfter(phase)
        }

    /**
     * The peer ended the TLS connection with an alert during [phase], and the platform tells only that it was one of [oneOf]
     * (Network.framework gives `certificate_unknown` and `certificate_required` one status).
     */
    @Value
    class RefusedByPeerAs
        @InternalSocketApi
        constructor(
            val oneOf: List<TlsAlert>,
            val phase: TlsIoPhase,
            internal val peer: PeerProof,
        ) : TlsFault {
            constructor(oneOf: List<TlsAlert>, phase: TlsIoPhase) : this(oneOf, phase, PeerProof.None)

            override val description: String get() = "The peer ended the TLS ${phase.phrase} with one of the alerts $oneOf"
            override val state: FailureFacts.State
                get() = if (phase == TlsIoPhase.Handshake) TransportStates.neverOpened else TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry
                get() = if (oneOf.isNotEmpty() && oneOf.all { it.retryAfter(phase) === Retry.NotAsIs }) Retry.NotAsIs else Retry.Transient
        }

    /**
     * The TLS library of this platform takes [name] as no server name (the JVM's takes letters, digits and inner hyphens in a label, RFC 952),
     * and the certificate has to be checked against the name, so no connect was made: nothing was resolved or dialled. Another name for the
     * host helps, or a certificate check that names no host (`HostnameCheck.Skipped`), which connects without SNI.
     */
    @Value
    class ServerNameNotTaken(
        val name: String,
    ) : TlsFault {
        override val description: String
            get() =
                "The TLS library of this platform takes '$name' as no server name (only letters, digits and inner hyphens in a label), " +
                    "so the certificate cannot be checked against it. Connect by another name, or use a certificate check " +
                    "that skips the host name (HostnameCheck.Skipped), which connects without SNI"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Caller
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The TLS stack failed and said [detail]. */
    @Value
    class Platform(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = detail.textOr("TLS failure")
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The TLS stack failed during [phase] and said [detail]. */
    @Value
    class IoFailed(
        val phase: TlsIoPhase,
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = "TLS ${phase.phrase} failed" + detail.suffix()
        override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.Transient
    }

    /** The handshake did not finish within [limit]. */
    @Value
    class HandshakeTimedOut(
        val limit: Duration,
    ) : TlsFault {
        override val description: String get() = "The TLS handshake did not finish within $limit"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Time
        override val retry: Retry get() = Retry.Transient
    }

    /** A setup [step] failed. */
    @Value
    class SetupFailed(
        val step: TlsSetupStep,
    ) : TlsFault {
        override val description: String get() = "Failed to ${step.phrase}"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = step.retry
    }

    /** No trust store could be loaded from any of [tried]. */
    @Value
    class TrustStoreNotLoaded(
        val tried: List<String>,
    ) : TlsFault {
        override val description: String get() = "Failed to load CA certificates. Tried: ${tried.joinToString()}, and default paths"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Local
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The peer settled on [picked], which was not among the offered application protocols. */
    @Value
    class ApplicationProtocolNotOffered(
        val picked: String,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on application protocol $picked, which was not offered"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The handshake settled on an application protocol this endpoint does not recognise. */
    data object ApplicationProtocolUnrecognised : TlsFault {
        override val description: String get() = "The handshake settled on an application protocol this endpoint does not offer"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The handshake settled on [protocol], which is not a TLS version. */
    @Value
    class NotATlsVersion(
        val protocol: String,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on $protocol, which is not a TLS version"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** The record's wire version [wire] is not a TLS one. */
    @Value
    class NotATlsWireVersion(
        val wire: Int,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on wire version 0x${wire.toString(16)}, which is not TLS"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }

    /** A client certificate exceeds [limit]. */
    @Value
    class CertificateTooLarge(
        val limit: ByteCount,
    ) : TlsFault {
        override val description: String get() = "A client certificate is larger than $limit"
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: Cause get() = Cause.Peer
        override val retry: Retry get() = Retry.NotAsIs
    }
}
