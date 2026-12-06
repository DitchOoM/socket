package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.RequestContent
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Why an HTTP/1.1 exchange finished in order: the code of its `End.ByPeer.Finished`. HTTP/1.1 sends no such code, so
 * these are what delimited the response (RFC 9112 §6.3). Closed: a `when` over them needs no `else`.
 */
@ExperimentalHttpApi
public enum class H1Code {
    /** The response's own framing ended it: no content (HEAD, 204, 304), its Content-Length, or the last chunk. */
    Complete,

    /**
     * The response had no length and the server finished the connection, which is what ends such content (§6.3 rule 8).
     * HTTP/1.1 cannot tell this from a cut connection.
     */
    UntilClose,

    /** The server switched protocols (101 to an Upgrade, 2xx to CONNECT): later bytes are the next protocol's. */
    Switched,
}

/** Whether an HTTP/1.1 client connection started an exchange. An open set. */
@ExperimentalHttpApi
@JvmInline
public value class Begun private constructor(
    public val raw: Int,
) {
    override fun toString(): String =
        when (this) {
            Started -> "Begun.Started"
            Busy -> "Begun.Busy"
            else -> "Begun.Closed"
        }

    public companion object {
        /** The exchange is the connection's now: its request goes out at the next flush. */
        public val Started: Begun = Begun(0)

        /** Another exchange is in flight on this connection (HTTP/1.1 carries one at a time): use another connection. */
        public val Busy: Begun = Begun(1)

        /** The connection takes no more requests (it is closing, closed, failed or switched protocols). */
        public val Closed: Begun = Begun(2)
    }
}

/**
 * The settings of one HTTP/1.1 connection. Built from [Default] with one `with…` per field, each returning a new value.
 */
@ExperimentalHttpApi
public class H1Settings private constructor(
    /** The bounds on each head and trailer section read. */
    public val headLimits: HeadLimits,
    /**
     * How long a request with `Expect: 100-continue` waits for the interim answer before its content goes anyway
     * (RFC 9110 §10.1.1).
     */
    public val continueWait: Duration,
) {
    public fun withHeadLimits(limits: HeadLimits): H1Settings = H1Settings(limits, continueWait)

    /** @throws WaitOutOfRange when [wait] is negative. */
    public fun withContinueWait(wait: Duration): H1Settings {
        if (wait.isNegative()) throw WaitOutOfRange(wait)
        return H1Settings(headLimits, wait)
    }

    override fun toString(): String = "H1Settings($headLimits, continueWait=$continueWait)"

    public companion object {
        /** [HeadLimits.Default]; one second for 100-continue (the figure curl and Go use). */
        public val Default: H1Settings = H1Settings(HeadLimits.Default, 1.seconds)
    }
}

/** [H1Settings.withContinueWait] was given [wait], below zero. */
@ExperimentalHttpApi
public class WaitOutOfRange(
    public val wait: Duration,
) : IllegalArgumentException() {
    override fun toString(): String = "WaitOutOfRange($wait)"
}

/** Trailers for content framed by Content-Length: only the chunked coding carries them (RFC 9112 §7.1.2). */
@ExperimentalHttpApi
public class TrailersNeedChunked : IllegalArgumentException() {
    override fun toString(): String = "TrailersNeedChunked"
}

/**
 * A request's framing and its content disagree: [RequestContent.None] for a head that declares content, content for an
 * HTTP/1.0 head without Content-Length (1.0 has no chunked coding), or a Transfer-Encoding other than `chunked`.
 */
@ExperimentalHttpApi
public class ContentFramingMismatch : IllegalArgumentException() {
    override fun toString(): String = "ContentFramingMismatch"
}

/**
 * `send` was given a request that may switch protocols (CONNECT, or an Upgrade field), or `upgrade` one that cannot:
 * the bytes after a switch need the machine `upgrade` takes.
 */
@ExperimentalHttpApi
public class UpgradeMismatch : IllegalArgumentException() {
    override fun toString(): String = "UpgradeMismatch"
}
