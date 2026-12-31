package com.ditchoom.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.failureKind
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PlatformDetail

/**
 * Why `connectWebTransport` made no session (RFC 9220, draft-ietf-webtrans-http3). Every engine answers one of these: the HTTP/3 one and
 * the browser's. The session is the owner's: a connect that failed holds nothing, and nothing was sent that a peer could act on as a session.
 *
 * Six cases, from what a caller does about them. [kind] says whether another try is any use; the case says what to change if it is not:
 *
 * ```text
 * SessionNotOpened
 * +-- NoConnection        why: NotOpened (no connection to the server: the dial's own reason, whole)
 * +-- Refused             status: Status (the server answered the CONNECT with a status that is no 2xx)
 * +-- CannotWebTransport  PeerDoesNotSupport, PeerSessionLimit, SessionLimitReached, ConnectionGoingAway, SettingsDeadlinePassed,
 * |                       ConnectDeadlinePassed
 * +-- Ended               end: End (the connection, or the CONNECT's stream, ended before there was a session)
 * +-- BadSetup            NotEnabledLocally, DialCheckNotPossible, PinsAfterTheHandshake, ProtocolUnencodable
 * \-- NotKnown           ProtocolMismatch, MalformedConnectResponse, PlatformFailed, Unnamed
 * ```
 *
 * The cases inside [CannotWebTransport], [BadSetup] and [NotKnown] may grow in a later version, so a `when` that lists cases must also name
 * the group (or have an `else`), and the compiler asks for it.
 *
 * ```kotlin skip="sample: the app's own"
 * connectWebTransport(engine, url) { chat() }.fold({ it }, { why ->
 *     when (why) {
 *         is SessionNotOpened.NoConnection -> "no connection: ${why.why}"
 *         is SessionNotOpened.Refused -> "the server said ${why.status.code}"
 *         is SessionNotOpened.CannotWebTransport -> "not on this server: $why"
 *         is SessionNotOpened.Ended -> "ended: ${why.end}"
 *         is SessionNotOpened.BadSetup -> "fix the call: $why"
 *         is SessionNotOpened.NotKnown -> "unexpected: $why"
 *     }
 * })
 * ```
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
sealed interface SessionNotOpened : Failure {
    /** No connection to the server was made, for [why]: the dial's own reason, kept whole. [kind] is [why]'s. */
    @Value
    class NoConnection(
        val why: NotOpened,
    ) : SessionNotOpened {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is NoConnection && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/WebTransport/SessionNotOpened/NoConnection(why=$why)"
    }

    /**
     * The server answered the session-establishing request with a status that is no 2xx (RFC 9220). The [status] is first-class, so a caller can
     * tell a `401` from a `404` without parsing a message. A browser may not surface the status of a refused connect: it answers [NotKnown.PlatformFailed].
     */
    @OptIn(ExperimentalHttpApi::class)
    @Value
    class Refused(
        val status: Status,
    ) : SessionNotOpened {
        override val kind: FailureKind get() = status.failureKind(RetryHint.Unstated)

        override fun equals(other: Any?): Boolean = other is Refused && other.status == status

        override fun hashCode(): Int = status.hashCode()

        override fun toString(): String = "Failure/WebTransport/SessionNotOpened/Refused(status=${status.code})"
    }

    /** The connection is there, and no session is to be had on it: the peer lacks WebTransport, a limit is reached, or the peer said nothing in time. */
    sealed interface CannotWebTransport : SessionNotOpened {
        /** The peer did not advertise WebTransport support, a structural gap on the far end: [missing] names what its settings lack. */
        @Value
        class PeerDoesNotSupport(
            val missing: PlatformDetail,
        ) : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.declined

            override fun equals(other: Any?): Boolean = other is PeerDoesNotSupport && other.missing == missing

            override fun hashCode(): Int = missing.hashCode()

            override fun toString(): String =
                "Failure/WebTransport/SessionNotOpened/CannotWebTransport/PeerDoesNotSupport(missing=$missing)"
        }

        /**
         * The server keeps one session per connection and rejected the next CONNECT (`H3_REQUEST_REJECTED`) on each of [attempts] tries,
         * though every session this client ended had finished: the peer's session limit is reached.
         */
        @Value
        class PeerSessionLimit(
            val attempts: Int,
        ) : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.busy

            override fun equals(other: Any?): Boolean = other is PeerSessionLimit && other.attempts == attempts

            override fun hashCode(): Int = attempts

            override fun toString(): String =
                "Failure/WebTransport/SessionNotOpened/CannotWebTransport/PeerSessionLimit(attempts=$attempts)"
        }

        /** [open] sessions are open on the connection and neither end's limit allows another. */
        @Value
        class SessionLimitReached(
            val open: UInt,
        ) : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.busy

            override fun equals(other: Any?): Boolean = other is SessionLimitReached && other.open == open

            override fun hashCode(): Int = open.hashCode()

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/CannotWebTransport/SessionLimitReached(open=$open)"
        }

        /** The server sent GOAWAY: a new session needs a new connection. */
        data object ConnectionGoingAway : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/CannotWebTransport/ConnectionGoingAway"
        }

        /** The peer's settings did not arrive within the read deadline. */
        data object SettingsDeadlinePassed : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/CannotWebTransport/SettingsDeadlinePassed"
        }

        /** No answer to the CONNECT came within the read deadline. */
        data object ConnectDeadlinePassed : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/CannotWebTransport/ConnectDeadlinePassed"
        }

        private class NameTheGroup private constructor() : CannotWebTransport {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedCannotWebTransport"
        }
    }

    /**
     * The connection ended with [end] before there was a session, or the CONNECT's own stream did: the server reset it ([End.PeerReset], with the
     * HTTP/3 code), or the connection was closed. [kind] is the end's.
     */
    @Value
    class Ended(
        val end: End,
    ) : SessionNotOpened {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is Ended && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/WebTransport/SessionNotOpened/Ended(end=$end)"
    }

    /** What the caller asked or configured cannot open a session, whatever the server: the same call fails again, so another try needs another call. */
    sealed interface BadSetup : SessionNotOpened {
        override val kind: FailureKind get() = FailureKind.wrongCall

        /** WebTransport was not enabled locally (no options at bootstrap): a local misconfiguration. */
        data object NotEnabledLocally : BadSetup {
            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/BadSetup/NotEnabledLocally"
        }

        /**
         * The config has a [com.ditchoom.transport.DialCheck], and a browser dials by itself without saying which address, so the check cannot be
         * asked: nothing was dialled.
         */
        data object DialCheckNotPossible : BadSetup {
            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/BadSetup/DialCheckNotPossible"
        }

        /**
         * The options pin the server's certificate, and the connection the session was to open on was made before: a pin is checked in the
         * handshake, so it cannot be asked any more. Nothing was sent.
         */
        data object PinsAfterTheHandshake : BadSetup {
            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/BadSetup/PinsAfterTheHandshake"
        }

        /** The offered protocol [name] has a character a Structured Field String cannot carry. */
        @Value
        class ProtocolUnencodable(
            val name: String,
        ) : BadSetup {
            override fun equals(other: Any?): Boolean = other is ProtocolUnencodable && other.name == name

            override fun hashCode(): Int = name.hashCode()

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/BadSetup/ProtocolUnencodable(name=$name)"
        }

        private class NameTheGroup private constructor() : BadSetup {
            override fun toString(): String = "Failure/UnnamedBadSetup"
        }
    }

    /**
     * What no other case names: the peer's answer broke a rule, a platform said something of its own, or a layer below answered a failure that
     * this call does not name ([Unnamed], which is also told to the defects of engines). Each case keeps what was said.
     */
    sealed interface NotKnown : SessionNotOpened {
        /** The server chose the protocol [answered], which was not offered. */
        @Value
        class ProtocolMismatch(
            val answered: String,
        ) : NotKnown {
            override val kind: FailureKind get() = FailureKind.peerBroken

            override fun equals(other: Any?): Boolean = other is ProtocolMismatch && other.answered == answered

            override fun hashCode(): Int = answered.hashCode()

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/NotKnown/ProtocolMismatch(answered=$answered)"
        }

        /** The CONNECT answer broke HTTP/3's rules; [violation] is the transport's rendering of which. */
        @Value
        class MalformedConnectResponse(
            val violation: PlatformDetail,
        ) : NotKnown {
            override val kind: FailureKind get() = FailureKind.peerBroken

            override fun equals(other: Any?): Boolean = other is MalformedConnectResponse && other.violation == violation

            override fun hashCode(): Int = violation.hashCode()

            override fun toString(): String =
                "Failure/WebTransport/SessionNotOpened/NotKnown/MalformedConnectResponse(violation=$violation)"
        }

        /**
         * A platform failed with [detail] (a browser's `WebTransportError` text, the connect that failed) and gave nothing the cases above name.
         * The one place a platform's words reach this type, diagnostic only.
         */
        @Value
        class PlatformFailed(
            val detail: PlatformDetail,
        ) : NotKnown {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun equals(other: Any?): Boolean = other is PlatformFailed && other.detail == detail

            override fun hashCode(): Int = detail.hashCode()

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/NotKnown/PlatformFailed(detail=$detail)"
        }

        /** A layer below answered [why], which this call does not name: it is kept whole, and its [kind] is [why]'s. */
        @Value
        class Unnamed(
            val why: Failure,
        ) : NotKnown {
            override val kind: FailureKind get() = why.kind

            override fun equals(other: Any?): Boolean = other is Unnamed && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "Failure/WebTransport/SessionNotOpened/NotKnown/Unnamed(why=$why)"
        }

        private class NameTheGroup private constructor() : NotKnown {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotKnown"
        }
    }
}
