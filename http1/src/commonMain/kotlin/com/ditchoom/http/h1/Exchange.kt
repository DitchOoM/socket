package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.sansio.ChainedBytes
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Put
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What an HTTP/1.1 client connection hands up for the exchange in flight, on the lane. Implemented by the call layer.
 * Calls arrive in order: [head] for each interim (1xx) response and then the final one, [piece] for each run of the
 * final response's content, [ended] once, last.
 */
@ExperimentalHttpApi
public interface ResponseEvents {
    /** A response head, interim or final; valid only inside this call (`toHead` copies it). */
    public fun head(response: ReceivedResponse)

    /** Content of the final response, kept without a copy. Release it once done; held pieces count against the link's bound. */
    public fun piece(content: Kept)

    /**
     * The exchange is over. `End.ByPeer.Finished` with an [H1Code] when the response was read whole, its trailers valid
     * only inside this call; `End.Failed.Protocol.Truncated` when the connection finished inside it (`receivedBytes == 0`
     * with nothing read: the server never answered); `End.Failed.Protocol.Violation` with an [H1Violation] code;
     * otherwise the link's own end.
     */
    public fun ended(end: End<*>)
}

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

/**
 * The request content, pulled when the connection can write it. Implemented by the call layer, whose operations record
 * the sealed pieces a caller encoded; the machine asks for them only on its lane, in its own `onFlush`.
 */
@ExperimentalHttpApi
public fun interface RequestContent {
    /** Offer what is ready to [out]: pieces in order, then `finish` once. Offer nothing when nothing is ready. */
    public fun writeTo(out: ContentOutlet)

    public companion object {
        /** No content: the request's own fields say so (no Transfer-Encoding, no Content-Length above zero). */
        public val None: RequestContent = RequestContent { }
    }
}

/** Where [RequestContent.writeTo] offers the content. The connection frames it (Content-Length or chunked). */
@ExperimentalHttpApi
public interface ContentOutlet {
    /**
     * Takes the sealed bytes [piece], position to limit. [Put.Taken] passes them to the connection; [Put.Full] changes
     * nothing: offer the same piece again on the next call.
     *
     * @throws ContentLengthMismatch when the pieces pass the request's Content-Length.
     */
    public fun piece(piece: ChainedBytes): Put

    /**
     * Ends the content, with [trailers] after it ([Fields.Empty] for none). [Put.Full]: call again on the next call.
     *
     * @throws ContentLengthMismatch when fewer bytes than the request's Content-Length were offered.
     * @throws TrailersNeedChunked when [trailers] are given for content framed by Content-Length.
     */
    public fun finish(trailers: Fields): Put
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

/** The content offered passes, or falls short of, the request's Content-Length: [declared] bytes, [offered] offered. */
@ExperimentalHttpApi
public class ContentLengthMismatch(
    public val declared: Long,
    public val offered: Long,
) : IllegalStateException() {
    override fun toString(): String = "ContentLengthMismatch(declared=$declared, offered=$offered)"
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
