package com.ditchoom.transport

import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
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

/**
 * Why a connection closed locally or by the platform: the leaves of [TransportFailure.Closed] that name no peer behavior. The message is
 * derived from the leaf on demand, so nothing is built on the throw path.
 */
sealed interface ClosedFault : TransportFailure.Closed {
    /** The socket was closed (by this side) before the call was admitted. */
    data object Closed : ClosedFault {
        override val description: String get() = "Socket is closed"
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Socket/Closed/Closed"
    }

    /** A write after this side ended its direction with `closeWrite` (a FIN): reads go on, writes are over. A write answers `End.WeFinished`. */
    data object WriteFinished : ClosedFault {
        override val description: String get() = "This side already ended its direction"
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Socket/Closed/WriteFinished"
    }

    /** The socket closed while a [operation] was in flight. */
    @Value
    class ClosedDuring(
        val operation: SocketOperation,
    ) : ClosedFault {
        override val description: String get() = "Socket closed during ${operation.phrase}"
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Socket/Closed/ClosedDuring(operation=$operation)"
    }

    /** Node reported the socket closed after a transmission error. */
    data object ClosedAfterTransmissionError : ClosedFault {
        override val description: String get() = "Socket closed after a transmission error"
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/Socket/Closed/ClosedAfterTransmissionError"
    }

    /** The socket never connected. */
    data object NotConnected : ClosedFault {
        override val description: String get() = "Socket is not connected"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Closed/NotConnected"
    }

    /** The loop that owned the socket stopped because it failed: a defect of this library, and the connection is gone with it. */
    data object LoopStopped : ClosedFault {
        override val description: String get() = "The socket's loop stopped"
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Closed/LoopStopped"
    }

    /** A write was cancelled with its bytes in flight, so the socket closed. */
    data object WriteCancelledInFlight : ClosedFault {
        override val description: String get() = "A write was cancelled with its bytes in flight: the socket closed"
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Socket/Closed/WriteCancelledInFlight"
    }

    /** A read or write answered [failure]. */
    @Value
    class Answered(
        val failure: Failure,
    ) : ClosedFault {
        override val description: String get() = "The operation answered $failure"
        override val kind: FailureKind get() = failure.kind

        override fun toString(): String = "Failure/Socket/Closed/Answered(failure=$failure)"
    }

    /** The platform closed the socket and said [detail]. */
    @Value
    class Platform(
        val detail: PlatformDetail,
    ) : ClosedFault {
        override val description: String get() = detail.textOr("Socket closed")
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/Socket/Closed/Platform(detail=$detail)"
    }
}

/** Why a socket I/O call failed with no more specific area: the leaves of [TransportFailure.Io]. The message is derived on demand. */
sealed interface IoFault : TransportFailure.Io {
    /**
     * The platform failed [site] with [code], a code this library has no row for. The code is kept raw so a field report can name it and a later
     * release can map it; [platform] is the platform's own words, diagnostic only. Who is behind it is not known, so it is [FailureKind.Unexpected].
     * Every unmapped code is counted by the observer.
     */
    @Value
    class Unmapped(
        val site: SocketOperation,
        val code: PlatformCode,
        val platform: PlatformDetail = PlatformDetail.None,
    ) : IoFault {
        override val description: String get() = "Unmapped platform failure during ${site.phrase}: $code" + platform.suffix()
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Io/Unmapped(site=$site, code=$code, platform=$platform)"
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
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Io/CallRejected(operation=$operation, code=$code, platform=$platform)"
    }

    /** A connect was cancelled before it finished. */
    data object ConnectCancelled : IoFault {
        override val description: String get() = "Connection cancelled"
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Socket/Io/ConnectCancelled"
    }

    /** A send of [size] could not be allocated. */
    @Value
    class SendAllocationFailed(
        val size: ByteCount,
    ) : IoFault {
        override val description: String get() = "Could not allocate a $size send"
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/Socket/Io/SendAllocationFailed(size=$size)"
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
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/Socket/Io/NoEphemeralPort(attempts=$attempts, range=$range, last=$last)"
    }

    /** The buffer exposes no memory address the kernel could read or write in place. */
    data object BufferNotAddressable : IoFault {
        override val description: String get() = "Buffer has no accessible memory for io_uring"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Io/BufferNotAddressable"
    }

    /** [port] could not be listened on: its IPv4 half is unavailable, as [platform] says. */
    @Value
    class PortUnavailable(
        val port: Port,
        val platform: PlatformDetail,
    ) : IoFault {
        override val description: String get() = "Cannot listen on port $port: its IPv4 half is unavailable" + platform.suffix()
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/Socket/Io/PortUnavailable(port=$port, platform=$platform)"
    }

    /** [host] is not an address literal of the family asked for. */
    @Value
    class InvalidAddress(
        val host: String,
    ) : IoFault {
        override val description: String get() = "Invalid IP address: $host"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Io/InvalidAddress(host=$host)"
    }

    /** The platform returned no connection object. */
    data object ConnectionNotCreated : IoFault {
        override val description: String get() = "Failed to create the platform connection"
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Io/ConnectionNotCreated"
    }

    /** This platform gives an app no sockets: a browser, or WebAssembly. Nothing was resolved, dialled or bound. */
    data object NoSockets : IoFault {
        override val description: String get() = "This platform gives an app no sockets"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Io/NoSockets"
    }

    /** The platform returned no configured listener. */
    data object ListenerNotConfigured : IoFault {
        override val description: String get() = "Failed to configure the server listener"
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Io/ListenerNotConfigured"
    }

    /** A stream failed as [failure] says. */
    @Value
    class StreamFailed(
        val failure: Failure,
    ) : IoFault {
        override val description: String get() = "The stream failed: $failure"
        override val kind: FailureKind get() = failure.kind

        override fun toString(): String = "Failure/Socket/Io/StreamFailed(failure=$failure)"
    }
}

/** A step of building a TLS context or session that can fail with no platform text. */
enum class TlsSetupStep(
    internal val phrase: String,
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
    HandshakeThread("start a handshake: every thread for them is held by a trust check whose caller left"),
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
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/Socket/Tls/HandshakeFailed(detail=$detail)"
    }

    /** The peer's certificate failed validation (untrusted, expired, name mismatch...) and the TLS stack said [detail]. */
    @Value
    class CertificateInvalid(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = detail.textOr("Peer certificate validation failed")
        override val kind: FailureKind get() = FailureKind.notSecure

        override fun toString(): String = "Failure/Socket/Tls/CertificateInvalid(detail=$detail)"
    }

    /**
     * The peer ended the TLS connection with [alert] during [phase]. Its [kind] is what the alert says in that phase,
     * the same on every transport and engine: an unknown CA, an expired certificate or a missing client
     * certificate is [FailureKind.Declined.LoginNeeded]; an internal error of the peer may pass. That is said of the one call; whether a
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
            override val kind: FailureKind get() = alert.kindIn(phase)

            override fun toString(): String = "Failure/Socket/Tls/RefusedByPeer(alert=$alert, phase=$phase, peer=$peer)"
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
            override val kind: FailureKind get() = oneOf.kindIn(phase)

            override fun toString(): String = "Failure/Socket/Tls/RefusedByPeerAs(oneOf=$oneOf, phase=$phase, peer=$peer)"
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
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Tls/ServerNameNotTaken(name=$name)"
    }

    /**
     * This platform's TLS cannot make the [CertificateCheck][com.ditchoom.transport.tls.CertificateCheck] that was asked for, because its engine
     * does not have it yet: nothing was resolved or dialled. It exists only while the engines are being built; no release has it.
     */
    @InternalSocketApi
    data object NotBuiltYet : TlsFault {
        override val description: String get() = "The TLS of this platform cannot make this certificate check yet"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Tls/NotBuiltYet"
    }

    /** The TLS stack failed and said [detail]. */
    @Value
    class Platform(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = detail.textOr("TLS failure")
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Tls/Platform(detail=$detail)"
    }

    /**
     * The system made no identity of a certificate and key that show no fault, and said [detail]: its trust service was not there, or it had no
     * memory. The [identity][com.ditchoom.transport.tls.TlsIdentity] is not at fault ([TransportFailure.Tls.IdentityUnusable]), and the same call may
     * succeed a moment later.
     */
    @Value
    class IdentityNotMade(
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = "The system made no TLS identity" + detail.suffix()
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/Socket/Tls/IdentityNotMade(detail=$detail)"
    }

    /** The TLS stack failed during [phase] and said [detail]. */
    @Value
    class IoFailed(
        val phase: TlsIoPhase,
        val detail: PlatformDetail,
    ) : TlsFault {
        override val description: String get() = "TLS ${phase.phrase} failed" + detail.suffix()
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/Socket/Tls/IoFailed(phase=$phase, detail=$detail)"
    }

    /** The handshake did not finish within [limit]. */
    @Value
    class HandshakeTimedOut(
        val limit: Duration,
    ) : TlsFault {
        override val description: String get() = "The TLS handshake did not finish within $limit"
        override val kind: FailureKind get() = FailureKind.tooSlow

        override fun toString(): String = "Failure/Socket/Tls/HandshakeTimedOut(limit=$limit)"
    }

    /** A setup [step] failed. */
    @Value
    class SetupFailed(
        val step: TlsSetupStep,
    ) : TlsFault {
        override val description: String get() = "Failed to ${step.phrase}"
        override val kind: FailureKind get() = step.kind

        override fun toString(): String = "Failure/Socket/Tls/SetupFailed(step=$step)"
    }

    /** No trust store could be loaded from any of [tried]. */
    @Value
    class TrustStoreNotLoaded(
        val tried: List<String>,
    ) : TlsFault {
        override val description: String get() = "Failed to load CA certificates. Tried: ${tried.joinToString()}, and default paths"
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun toString(): String = "Failure/Socket/Tls/TrustStoreNotLoaded(tried=$tried)"
    }

    /**
     * The process was started with [option], and Node does not say which roots that has it trust. The check needs to know them: it has a pin beside
     * the system's roots, or roots of the app's own beside them, or the client's identity is a PKCS#12 store. Nothing was resolved or dialled.
     */
    @Value
    class SystemRootsNotListed(
        val option: String,
    ) : TlsFault {
        override val description: String
            get() = "Node was started with $option and does not list the roots it trusts for that, which this certificate check has to know"
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/Socket/Tls/SystemRootsNotListed(option=$option)"
    }

    /** The peer settled on [picked], which was not among the offered application protocols. */
    @Value
    class ApplicationProtocolNotOffered(
        val picked: String,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on application protocol $picked, which was not offered"
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/Socket/Tls/ApplicationProtocolNotOffered(picked=$picked)"
    }

    /** The handshake settled on an application protocol this endpoint does not recognise. */
    data object ApplicationProtocolUnrecognised : TlsFault {
        override val description: String get() = "The handshake settled on an application protocol this endpoint does not offer"
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/Socket/Tls/ApplicationProtocolUnrecognised"
    }

    /** The handshake settled on [protocol], which is not a TLS version. */
    @Value
    class NotATlsVersion(
        val protocol: String,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on $protocol, which is not a TLS version"
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/Socket/Tls/NotATlsVersion(protocol=$protocol)"
    }

    /** The record's wire version [wire] is not a TLS one. */
    @Value
    class NotATlsWireVersion(
        val wire: Int,
    ) : TlsFault {
        override val description: String get() = "The handshake settled on wire version 0x${wire.toString(16)}, which is not TLS"
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/Socket/Tls/NotATlsWireVersion(wire=$wire)"
    }

    /** A client certificate exceeds [limit]. */
    @Value
    class CertificateTooLarge(
        val limit: ByteCount,
    ) : TlsFault {
        override val description: String get() = "A client certificate is larger than $limit"
        override val kind: FailureKind get() = FailureKind.notSecure

        override fun toString(): String = "Failure/Socket/Tls/CertificateTooLarge(limit=$limit)"
    }
}
