@file:MustUseReturnValues

package com.ditchoom.http.h2.client

import com.ditchoom.http.CallFailed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Fields
import kotlin.time.Duration

/**
 * One HTTP/2 request stream, a handle. The request had no content (its HEADERS carried END_STREAM), so there is no send half to write.
 * For a request with content, see [Http2Exchange].
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http2Call {
    /** The stream's id on the connection. */
    public val stream: H2Stream

    /**
     * Waits for the final response head (RFC 9113 section 8.1) and answers the response. Interim (1xx) heads that arrive after this
     * call are told to [interim]; one that arrived before it is dropped (`100 Continue` is the machine's own). Failures: `NotProcessed`
     * (a GOAWAY below this stream, REFUSED_STREAM: safe to send again whatever the method), `End.PeerReset(code)`, `End.Lost`, an
     * `H2Violation`. Every call answers the same response.
     */
    public suspend fun response(interim: InterimHeads = InterimHeads.Ignore): Outcome<Http2Response, CallFailed>

    /** RST_STREAM([code]): BOTH directions end (RFC 9113 sections 5.1 and 6.4). Never suspends; the first end wins. */
    public fun reset(code: H2StreamCode)
}

/**
 * An [Http2Call] whose request has content, written through [body] while the response is read (full duplex).
 *
 * The sender is a separate coroutine from the one that reads the response, so a sender that waits on a slow source never delays the
 * answer: the answer is the reader's at once. After an error status stops the content, [body]'s next write, and a write that waits,
 * answer the end ([com.ditchoom.outcome.End.WeReset]); a sender that waits on a slow source should react to it, or it goes on
 * producing content nobody reads.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http2Exchange : Http2Call {
    /** The request content. [SendStream.closeWrite] is END_STREAM on the last DATA. */
    public val body: Http2RequestBody
}

/**
 * The content of a request. A plain [SendStream]: HTTP/2 has no per-direction reset (RST_STREAM ends both), so [Http2Call.reset] is
 * on the stream.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
@OptIn(InternalIoApi::class)
public interface Http2RequestBody : SendStream {
    /**
     * Ends our direction after every byte written: END_STREAM on HTTP/2 and HTTP/3, the chunked content's last chunk or the connection's
     * end on HTTP/1.1. Its failures are those of a write: the exchange or the connection [com.ditchoom.outcome.End]ed first, or the wait passed.
     */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>

    /**
     * Ends the content with a trailing HEADERS and END_STREAM (RFC 9113 section 8.1), once every byte written before it went out, and
     * answers when the connection took [trailers] (they are the caller's again then). A pseudo-field or a connection-specific field in
     * [trailers] is `FieldNotAllowed`.
     */
    public suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent>
}

/**
 * What a response's content is: every [com.ditchoom.io.ByteIn] verb, read in place, the peer's credit returned as each piece is released,
 * or at once for a piece `retainAll` / `retain()` keeps (its memory stays pinned until the kept bytes are closed, nothing is copied).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
@OptIn(InternalIoApi::class)
public interface Http2ResponseBody : ReceiveStream

/**
 * Interim (1xx) response heads of one request, told as they arrive (103 Early Hints and others; `100 Continue` is the machine's own).
 * [interim] runs on the connection's lane: keep it short. A throw out of it resets this stream with INTERNAL_ERROR.
 */
@ExperimentalHttpApi
public fun interface InterimHeads {
    /** [head], lent for this call only (`toHead` copies it). */
    public fun interim(head: ReceivedHead)

    public companion object {
        /** Interim heads are not wanted. */
        public val Ignore: InterimHeads = InterimHeads { }
    }
}

/**
 * One extended CONNECT tunnel (RFC 8441) on an [Http2Connection]: an exchange whose request content is our direction of the tunnel
 * ([body]) and whose response content is the peer's. [response] answers the server's final head: a 2xx opened the tunnel, any other
 * status is the server's refusal (its body, if any, is read as any response's). A handle: [close] releases it, and a tunnel still
 * running is reset with CANCEL (RFC 9113 section 6.4). Requests and tunnels share the connection and its stream limit.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public sealed interface Http2Tunnel :
    Http2Exchange,
    AutoCloseable {
    /**
     * The bounded goodbye of a graceful end, once our direction was ended ([Http2RequestBody.closeWrite]): waits at most [bound] for the
     * peer to end its direction. A peer that does not has the stream reset with CANCEL and the reads end `End.Lost(EndUnconfirmed)`
     * ([Goodbye.Unanswered]). Then the tunnel is released, as [close] does.
     */
    public suspend fun goodbye(bound: Duration): Goodbye

    /** Releases the tunnel at once: what is unread is closed and a stream still running is reset with CANCEL. Safe to call twice. */
    override fun close()
}

/** How a tunnel's goodbye ended. */
@ExperimentalHttpApi
public sealed interface Goodbye {
    /** The peer ended its direction within the bound. */
    public object PeerEnded : Goodbye {
        override fun toString(): String = "Goodbye.PeerEnded"
    }

    /** The peer did not; the stream was reset with CANCEL. */
    public object Unanswered : Goodbye {
        override fun toString(): String = "Goodbye.Unanswered"
    }
}
