package com.ditchoom.transport

import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlin.time.Duration

/** What a socket was doing when a fault ended it. */
enum class SocketOperation(
    internal val phrase: String,
) {
    Connect("connect"),
    Accept("accept"),
    Read("read"),
    Write("write"),
}

/**
 * Why a [SocketClosedException.General] closed. The fault is the source of truth; the exception's message is derived from it on demand,
 * so nothing is built on the throw path.
 */
sealed interface ClosedFault {
    /** Human-readable rendering, built lazily by the exception's message. */
    fun describe(): String

    /** The socket was closed (by this side) before the call was admitted. */
    data object Closed : ClosedFault {
        override fun describe() = "Socket is closed"
    }

    /** The socket closed while a [operation] was in flight. */
    data class ClosedDuring(
        val operation: SocketOperation,
    ) : ClosedFault {
        override fun describe() = "Socket closed during ${operation.phrase}"
    }

    /** Node reported the socket closed after a transmission error. */
    data object ClosedAfterTransmissionError : ClosedFault {
        override fun describe() = "Socket closed after a transmission error"
    }

    /** The socket never connected. */
    data object NotConnected : ClosedFault {
        override fun describe() = "Socket is not connected"
    }

    /** The loop that owned the socket stopped. */
    data object LoopStopped : ClosedFault {
        override fun describe() = "The socket's loop stopped"
    }

    /** A write was cancelled with its bytes in flight, so the socket closed. */
    data object WriteCancelledInFlight : ClosedFault {
        override fun describe() = "A write was cancelled with its bytes in flight: the socket closed"
    }

    /** The stream ended as [end] says. */
    data class Ended(
        val end: End,
    ) : ClosedFault {
        override fun describe() = "The stream ended: $end"
    }

    /** The platform closed the socket and said [detail]. */
    data class Platform(
        val detail: PlatformDetail,
    ) : ClosedFault {
        override fun describe() = detail.textOr("Socket closed")
    }
}

/** Why a [SocketIOException] was thrown. The message is derived from it on demand. */
sealed interface IoFault {
    /** Human-readable rendering, built lazily by the exception's message. */
    fun describe(): String

    /** The platform failed and said [detail]. */
    data class Platform(
        val detail: PlatformDetail,
    ) : IoFault {
        override fun describe() = detail.textOr("I/O error")
    }

    /** A connect was cancelled before it finished. */
    data object ConnectCancelled : IoFault {
        override fun describe() = "Connection cancelled"
    }

    /** A send of [size] could not be allocated. */
    data class SendAllocationFailed(
        val size: ByteCount,
    ) : IoFault {
        override fun describe() = "Could not allocate a $size send"
    }

    /** [attempts] draws found no free ephemeral port. */
    data class NoEphemeralPort(
        val attempts: Int,
    ) : IoFault {
        override fun describe() = "No ephemeral port was free after $attempts draws"
    }

    /** The buffer exposes no memory address the kernel could read or write in place. */
    data object BufferNotAddressable : IoFault {
        override fun describe() = "Buffer has no accessible memory for io_uring"
    }

    /** [port] could not be listened on: its IPv4 half is unavailable, as [platform] says. */
    data class PortUnavailable(
        val port: Port,
        val platform: PlatformDetail,
    ) : IoFault {
        override fun describe() = "Cannot listen on port $port: its IPv4 half is unavailable" + platform.suffix()
    }

    /** [host] is not an address literal of the family asked for. */
    data class InvalidAddress(
        val host: String,
    ) : IoFault {
        override fun describe() = "Invalid IP address: $host"
    }

    /** The platform returned no connection object. */
    data object ConnectionNotCreated : IoFault {
        override fun describe() = "Failed to create the platform connection"
    }

    /** The platform returned no configured listener. */
    data object ListenerNotConfigured : IoFault {
        override fun describe() = "Failed to configure the server listener"
    }

    /** A stream failed as [failure] says. */
    data class StreamFailed(
        val failure: Failure,
    ) : IoFault {
        override fun describe() = "The stream failed: $failure"
    }
}

/** A step of building a TLS context or session that can fail with no platform text. */
enum class TlsSetupStep(
    internal val phrase: String,
) {
    ServerMethod("get the TLS server method"),
    ClientMethod("get the TLS client method"),
    Context("create the SSL context"),
    SslObject("create the SSL object"),
    AlpnOffer("configure the ALPN offer"),
    ClientTrustStore("load the CA certificates that verify clients"),
    SocketAttach("attach the socket to TLS"),
    HostnameVerification("configure hostname verification"),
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

/** Why a TLS exception was thrown. The message is derived from it on demand. */
sealed interface TlsFault {
    /** Human-readable rendering, built lazily by the exception's message. */
    fun describe(): String

    /** The TLS stack failed and said [detail]. */
    data class Platform(
        val detail: PlatformDetail,
    ) : TlsFault {
        override fun describe() = detail.textOr("TLS failure")
    }

    /** The TLS stack failed during [phase] and said [detail]. */
    data class IoFailed(
        val phase: TlsIoPhase,
        val detail: PlatformDetail,
    ) : TlsFault {
        override fun describe() = "TLS ${phase.phrase} failed" + detail.suffix()
    }

    /** The handshake did not finish within [limit]. */
    data class HandshakeTimedOut(
        val limit: Duration,
    ) : TlsFault {
        override fun describe() = "The TLS handshake did not finish within $limit"
    }

    /** A setup [step] failed. */
    data class SetupFailed(
        val step: TlsSetupStep,
    ) : TlsFault {
        override fun describe() = "Failed to ${step.phrase}"
    }

    /** No trust store could be loaded from any of [tried]. */
    data class TrustStoreNotLoaded(
        val tried: List<String>,
    ) : TlsFault {
        override fun describe() = "Failed to load CA certificates. Tried: ${tried.joinToString()}, and default paths"
    }

    /** The peer settled on [picked], which was not among the offered application protocols. */
    data class ApplicationProtocolNotOffered(
        val picked: String,
    ) : TlsFault {
        override fun describe() = "The handshake settled on application protocol $picked, which was not offered"
    }

    /** The handshake settled on an application protocol this endpoint does not recognise. */
    data object ApplicationProtocolUnrecognised : TlsFault {
        override fun describe() = "The handshake settled on an application protocol this endpoint does not offer"
    }

    /** The handshake settled on [protocol], which is not a TLS version. */
    data class NotATlsVersion(
        val protocol: String,
    ) : TlsFault {
        override fun describe() = "The handshake settled on $protocol, which is not a TLS version"
    }

    /** The record's wire version [wire] is not a TLS one. */
    data class NotATlsWireVersion(
        val wire: Int,
    ) : TlsFault {
        override fun describe() = "The handshake settled on wire version 0x${wire.toString(16)}, which is not TLS"
    }

    /** A client certificate exceeds [limit]. */
    data class CertificateTooLarge(
        val limit: ByteCount,
    ) : TlsFault {
        override fun describe() = "A client certificate is larger than $limit"
    }
}
