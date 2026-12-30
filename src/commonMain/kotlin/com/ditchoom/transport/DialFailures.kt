@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalOutcomeApi::class, ProtocolAuthor::class)

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * Nothing was opened, for [why]: refused, no route, no such host, no answer in time, a handshake that failed, an address that was not
 * allowed, a local port in use. [dialed] says where it was going when it failed. TCP, QUIC and `openUdp` all answer it. Its [kind] is [why]'s.
 */
class NotOpened
    @InternalSocketApi
    constructor(
        val why: TransportFailure,
        val dialed: Dialed,
    ) : RefusedDial,
        Described {
        override val kind: FailureKind get() = why.kind

        override fun describe(out: FactWriter) {
            out.put("why", why)
            out.put("dialed", Shown(dialed.toString()))
        }

        override fun equals(other: Any?): Boolean = other is NotOpened && why == other.why && dialed == other.dialed

        override fun hashCode(): Int = 31 * why.hashCode() + dialed.hashCode()

        /** Where it was going stands once: most of the reasons name it themselves. */
        override fun toString(): String =
            if (why.names(dialed)) "Failure/Socket/NotOpened($why)" else "Failure/Socket/NotOpened($why at $dialed)"
    }

/** Whether this says where the dial was going, and says [dialed]. */
private fun TransportFailure.names(dialed: Dialed): Boolean =
    when (this) {
        is TransportFailure.Connect -> this.dialed == dialed
        is TransportFailure.Timeout.Connect -> this.dialed == dialed
        is TransportFailure.Timeout.CheckingAddress -> this.dialed == dialed
        else -> false
    }

/** A server took no connection from a peer, for [why]: the connection was prepared and failed, or the peer was already gone. */
class NotAccepted
    @InternalSocketApi
    constructor(
        val why: TransportFailure,
    ) : Failure,
        Described {
        override val kind: FailureKind get() = why.kind

        override fun describe(out: FactWriter) = out.put("why", why)

        override fun equals(other: Any?): Boolean = other is NotAccepted && why == other.why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Socket/NotAccepted($why)"
    }

/**
 * The peer's certificate was not trusted, for [why], and nothing was sent to it. A single connect ends with this. What answered may not be the server: a login page
 * or a proxy of this network answers with a certificate of its own. So a session with a reconnect plan
 * dials on, at most once a minute and less and less often, and at once when the network changes.
 */
class Untrusted
    @InternalSocketApi
    constructor(
        val why: TrustFailure,
    ) : Failure {
        override val kind: FailureKind get() = FailureKind.notSecure

        override fun equals(other: Any?): Boolean = other is Untrusted && why == other.why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Socket/Untrusted($why)"
    }

/**
 * Why a peer's certificate was not trusted: its chain ([Chain]), a pinned leaf ([Pin]), or the TLS library's own check
 * during the handshake ([Alerted]).
 */
sealed interface TrustFailure : RefusalEvidence.OurVerdict {
    /** The trust store, or a verifier, refused the chain as [rejection] says. */
    class Chain
        @InternalSocketApi
        constructor(
            val rejection: PeerCertificateRejection,
        ) : TrustFailure {
            override fun equals(other: Any?): Boolean = other is Chain && rejection == other.rejection

            override fun hashCode(): Int = rejection.hashCode()

            override fun toString(): String = "Chain($rejection)"
        }

    /** A pinned leaf hash, or the W3C constraints on the pinned leaf, refused it as [failure] says. */
    class Pin
        @InternalSocketApi
        constructor(
            val failure: CertificateHashPinningFailure,
        ) : TrustFailure {
            override fun equals(other: Any?): Boolean = other is Pin && failure == other.failure

            override fun hashCode(): Int = failure.hashCode()

            override fun toString(): String = "Pin($failure)"
        }

    /**
     * The TLS library refused the chain during the handshake and closed with TLS alert [alert] (RFC 8446 §6.2), such as
     * `unknown_ca` (48) or `certificate_expired` (45); it reports nothing more.
     */
    class Alerted
        @InternalSocketApi
        constructor(
            val alert: TlsAlert,
        ) : TrustFailure {
            override fun equals(other: Any?): Boolean = other is Alerted && alert == other.alert

            override fun hashCode(): Int = alert.number

            override fun toString(): String = "Alerted(${alert.number})"
        }
}

/** Nothing was bound at [at], for [why]: the port is in use, say, or not this process's to take. TCP, QUIC and `bindUdp` all answer it. */
class NotBound
    @InternalSocketApi
    constructor(
        val at: BindTo,
        val why: TransportFailure,
    ) : Failure,
        Described {
        override val kind: FailureKind get() = why.kind

        override fun describe(out: FactWriter) {
            out.put("at", Shown(at.toString()))
            out.put("why", why)
        }

        override fun equals(other: Any?): Boolean = other is NotBound && at == other.at && why == other.why

        override fun hashCode(): Int = 31 * at.hashCode() + why.hashCode()

        override fun toString(): String = "Failure/Socket/NotBound(at=$at, $why)"
    }

/**
 * The server answered that it accepts none of the application protocols [offered] (RFC 7301 §3.2). It fails the dial; a session with a
 * reconnect plan dials on, at a slower and slower pace.
 */
class NoCommonProtocol
    @InternalSocketApi
    constructor(
        val offered: List<ApplicationProtocol>,
    ) : RefusedDial {
        override val kind: FailureKind get() = FailureKind.declined

        override fun equals(other: Any?): Boolean = other is NoCommonProtocol && offered == other.offered

        override fun hashCode(): Int = offered.hashCode()

        override fun toString(): String = "Failure/Socket/NoCommonProtocol(offered=$offered)"
    }
