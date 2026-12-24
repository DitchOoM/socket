@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * No link was made, for [why]: refused, no route, no such host, no answer in time, a handshake that failed. [dialed] says where the
 * connect was going when it failed. TCP and QUIC both answer it. Its facts ([FailureFacts]) are [why]'s: whether to dial again is its [retry].
 */
class Unreachable
    @InternalSocketApi
    constructor(
        val why: TransportFailure,
        val dialed: Dialed,
    ) : Unavailable,
        FailureFacts,
        Described {
        override val state: FailureFacts.State get() = why.state
        override val cause: FailureFacts.Cause get() = why.cause
        override val retry: FailureFacts.Retry get() = why.retry

        override fun describe(out: FactWriter) {
            out.put("why", why)
            out.put("dialed", Shown(dialed.toString()))
        }

        override fun equals(other: Any?): Boolean = other is Unreachable && why == other.why && dialed == other.dialed

        override fun hashCode(): Int = 31 * why.hashCode() + dialed.hashCode()

        override fun toString(): String = "Failure/Unavailable/Socket/Unreachable($why at $dialed)"
    }

/** A server took no connection from a peer, for [why]: the connection was prepared and failed, or the peer was already gone. */
class NotAccepted
    @InternalSocketApi
    constructor(
        val why: TransportFailure,
    ) : Unavailable,
        Described {
        override fun describe(out: FactWriter) = out.put("why", why)

        override fun equals(other: Any?): Boolean = other is NotAccepted && why == other.why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Unavailable/Socket/NotAccepted($why)"
    }

/**
 * The peer's certificate was not trusted, for [why], and nothing was sent to it. A single connect ends with this. What answered may not be the server: a login page
 * or a proxy of this network answers with a certificate of its own. So [retry] is `OnNetworkChange`, and a session with a reconnect plan
 * dials on, at most once a minute and less and less often, and at once when the network changes. It is `NotAsIs`, which ends a session,
 * for a pinned certificate that did match and that no pin can be made for ([CertificateHashPinningFailure.ValidityPeriodTooLong], say).
 */
class Untrusted
    @InternalSocketApi
    constructor(
        val why: TrustFailure,
    ) : Rejected,
        FailureFacts {
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Trust
        override val retry: FailureFacts.Retry get() = why.redial

        override fun equals(other: Any?): Boolean = other is Untrusted && why == other.why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Rejected/Socket/Untrusted($why)"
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

/** No server was bound at [at], for [why]: the port is in use, say, or not this process's to take. TCP and QUIC both answer it. */
class NotBound
    @InternalSocketApi
    constructor(
        val at: BindTo,
        val why: TransportFailure,
    ) : Unavailable,
        Described {
        override fun describe(out: FactWriter) {
            out.put("at", Shown(at.toString()))
            out.put("why", why)
        }

        override fun equals(other: Any?): Boolean = other is NotBound && at == other.at && why == other.why

        override fun hashCode(): Int = 31 * at.hashCode() + why.hashCode()

        override fun toString(): String = "Failure/Unavailable/Socket/NotBound(at=$at, $why)"
    }

/**
 * The server answered that it accepts none of the application protocols [offered] (RFC 7301 §3.2). It fails the dial; a session with a
 * reconnect plan dials on, at a slower and slower pace.
 */
class NoCommonProtocol
    @InternalSocketApi
    constructor(
        val offered: List<ApplicationProtocol>,
    ) : Unavailable,
        FailureFacts {
        override val state: FailureFacts.State get() = TransportStates.neverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Peer
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.NotAsIs

        override fun equals(other: Any?): Boolean = other is NoCommonProtocol && offered == other.offered

        override fun hashCode(): Int = offered.hashCode()

        override fun toString(): String = "Failure/Unavailable/Socket/NoCommonProtocol(offered=$offered)"
    }
