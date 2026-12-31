@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalOutcomeApi::class, ProtocolAuthor::class)

package com.ditchoom.transport

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.transport.tls.KeyPin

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
    ) : NotOpened.NotSecure {
        override val kind: FailureKind get() = FailureKind.notSecure

        override fun equals(other: Any?): Boolean = other is Untrusted && why == other.why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Socket/Untrusted($why)"
    }

/**
 * Why a peer's certificate was not trusted: its chain ([Chain]), a pinned key ([Key]) or certificate ([Hash]), or the TLS library's own check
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
    class Hash
        @InternalSocketApi
        constructor(
            val failure: CertificateHashPinningFailure,
        ) : TrustFailure {
            override fun equals(other: Any?): Boolean = other is Hash && failure == other.failure

            override fun hashCode(): Int = failure.hashCode()

            override fun toString(): String = "Hash($failure)"
        }

    /**
     * The certificate passed the rest, and none of the keys that count is pinned. [onThePath] are the server's: of the path that was checked, its
     * own first, or its own alone where nothing else counts. [pinned] are those asked for. Both print as `KeyPin.parse` reads them, so the right
     * one can be copied once it is known to be right.
     */
    class Key
        @InternalSocketApi
        constructor(
            val onThePath: List<KeyPin>,
            val pinned: Set<KeyPin>,
        ) : TrustFailure {
            override fun equals(other: Any?): Boolean = other is Key && onThePath == other.onThePath && pinned == other.pinned

            override fun hashCode(): Int = 31 * onThePath.hashCode() + pinned.hashCode()

            override fun toString(): String = "Key(onThePath=$onThePath, pinned=$pinned)"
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
