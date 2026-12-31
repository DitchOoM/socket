@file:MustUseReturnValues

package com.ditchoom.http.server

import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.SendStream
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlin.time.Duration

// The server lane every HTTP version shares: the exchange a handler is given, the request it reads, the response it writes, and the server
// that hands them out. HTTP/2 implements it (`http.h2.server`); HTTP/1.1 and HTTP/3 move onto it as their servers do. What is version
// specific (a stream id, a reset code, a request's kind) lives on the version's own sub-interface.

/**
 * A request as a server handler reads it. Valid until the handler returns: [head] is a copy in the connection's own memory, [body] is read
 * in place (the peer's flow-control credit goes back as each piece is released), and anything kept longer is kept with `retain()`.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface ServerRequest {
    /** The request's method, target and fields; for HTTP/2 its `Host` field is `:authority` when the request had one. Which host the request is for is [authority]. */
    public val head: RequestHead

    /**
     * The one authority the request is for, whatever version it came by and whichever of its two places named it ([RequestAuthority]): what
     * a route, a check or a cache key is made of.
     */
    public val authority: RequestAuthority

    /** The request's content: every [com.ditchoom.io.ByteIn] verb, read in place. Empty for a request that had none. */
    public val body: ReceiveStream

    /** The trailing field section: [Trailers.NotReached] until [body] was read to its end, then what the peer sent. Valid until the handler returns. */
    public fun trailers(): Trailers
}

/** The content of a response, written while the request is read (full duplex). A plain [SendStream]: [closeWrite] ends the response. */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
@OptIn(InternalIoApi::class)
public interface ServerResponseBody : SendStream {
    /**
     * Ends our direction after every byte written: END_STREAM on HTTP/2 and HTTP/3, the chunked content's last chunk or the connection's
     * end on HTTP/1.1. Its failures are those of a write: the exchange or the connection [com.ditchoom.outcome.End]ed first, or the wait passed.
     */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed>

    /**
     * Ends the response with a trailing field section after every byte written before it, and answers when the connection took
     * [trailers] (they are the caller's again then). A pseudo-field or a connection-specific field in [trailers] is `FieldNotAllowed`.
     */
    public suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent>
}

/**
 * One request and the answer to it, the handle a handler is called with. The handler must return a [Responded], and only answering
 * makes one: [respond] (a whole response, or a streamed one), or a reset on the version's own exchange. A handler that throws has its
 * stream reset, never the connection.
 *
 * Main-thread safe: nothing blocks. A handler runs on the server's workers, never on the connection's thread.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface ServerExchange {
    public val request: ServerRequest

    /**
     * Streams the response: [head], then [body] writes the content under the peer's windows, and the block's return ends the response.
     * Answers once the end of the response was written, or why it never was.
     */
    public suspend fun respond(
        head: ResponseHead,
        body: @IoDsl suspend ServerResponseBody.() -> Unit,
    ): Responded

    /** One shot: [head], then [content] (read in place, and still the caller's afterwards) and the end of the response. */
    public suspend fun respond(
        head: ResponseHead,
        content: ReadBuffer,
    ): Responded

    /** Head only, the response ends with it (204, 304, an answer to HEAD). */
    public suspend fun respond(head: ResponseHead): Responded

    /** [status] with [fields] and no content, in the version of the request: the short form of the one above. */
    public suspend fun respond(
        status: Status,
        fields: Fields = Fields.Empty,
    ): Responded = respond(headOf(status, fields))

    /** One shot: [status] with [fields], in the version of the request, then [content]. */
    public suspend fun respond(
        status: Status,
        content: ReadBuffer,
        fields: Fields = Fields.Empty,
    ): Responded = respond(headOf(status, fields), content)

    /** Streams the response: [status] with [fields], in the version of the request, then what [body] writes. */
    public suspend fun respond(
        status: Status,
        fields: Fields = Fields.Empty,
        body: @IoDsl suspend ServerResponseBody.() -> Unit,
    ): Responded = respond(headOf(status, fields), body)

    private fun headOf(
        status: Status,
        fields: Fields,
    ) = ResponseHead(status, request.head.version, fields)

    /**
     * An interim head (103 Early Hints) before the final response. `100 Continue` is the connection's own (sent when the request's content is first read, and only to a request that expects it), so it is refused here too. A final, 100 or 101 status, and any status once the final response began, is [com.ditchoom.http.StatusNotAllowedHere]; a stream that
     * is over is the end it came to.
     */
    public suspend fun interim(head: ResponseHead): Outcome<Unit, InterimNotSent>
}

/**
 * A bound HTTP server, whatever the version it speaks: [E] is that version's exchange. It has the shape of a TCP and a QUIC server: `bindX(where,
 * security, options, config) { serve { … } }`.
 *
 * It belongs to the owner that bound it: that owner's shutdown stops it accepting, says goodbye to every connection and lets the requests in
 * flight finish within its limit. A client that comes after the bind and before [serve] waits. A server that ends without [serve] ever being
 * called is told to the observer ([com.ditchoom.transport.ServerNeverServed]).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@IoDsl
@SubclassOptInRequired(InternalHttpApi::class)
public interface HttpListener<out E : ServerExchange> {
    /** The port bound: the one asked for, or the one the system picked. */
    public val port: Port

    /**
     * Runs [handler] once per well-formed request on every connection, on the config's workers
     * ([com.ditchoom.transport.TransportConfig.withWorkers]), with the exchange as its receiver. It returns what its answer became, and only
     * answering makes a [Responded]. A throw out of it is told to the observer and resets that one request, never the connection and never the server.
     *
     * Each connection belongs to the owner [group] picks for it before its first request is read: by default [ConnectionArrival.owner], this server's
     * own group, which ends with the owner that bound the server and is what [drain] ends. A connection whose owner already ended is closed.
     * There is no `onDrain`: HTTP says "please move" itself, with a GOAWAY or `Connection: close`.
     *
     * Returns once the server stopped accepting and every connection is over. Cancelling it is [stopAccepting], in the background.
     */
    public suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
        handler: @IoDsl suspend E.() -> Responded,
    )

    /**
     * Stops accepting and says goodbye to every connection this server accepted: its requests in flight finish, and one that
     * arrives meanwhile is told not to have been acted on, so its client sends it again elsewhere. Returns once each connection was told.
     * Safe to call again.
     */
    public suspend fun stopAccepting()

    /**
     * Stops accepting, then ends every connection of this server's own group (see [serve]) gracefully, spread evenly over [over], oldest first, each
     * within [each]'s limit: for a rolling deploy, where the new version takes the new connections while the old one finishes its requests. A
     * connection that `group` gave to another owner is that owner's to `drain`.
     */
    public suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful = Shutdown.Graceful(),
    ): ShutdownReport
}

/** How one served connection ended: [end] is why the link is over, [cut] how many exchanges it left without an answer. */
@ExperimentalHttpApi
public class ServedConnection(
    public val end: Failure,
    public val cut: Int,
) {
    override fun toString(): String = "ServedConnection(end=$end, cut=$cut)"
}
