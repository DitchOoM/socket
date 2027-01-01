@file:OptIn(InternalHttpApi::class)

package com.ditchoom.http.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.positiveWait
import com.ditchoom.io.Deadline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long an HTTP server waits for a client, whatever version it speaks: said once, and given to the options of each server. They are what
 * protects a server against a client that opens a connection and says nothing, sends its request drop by drop, or never reads its response.
 *
 * ```kotlin
 * import kotlin.time.Duration.Companion.minutes
 *
 * val waits = ServerWaits.Default.withHead(10.seconds).withContent(30.seconds).withIdle(2.minutes)
 * ```
 *
 * [Deadline.UntilClosed] is no limit. Of the four only [head] is one wait in all: progress begins the others anew, so none limits how long a large
 * request or response may take. Built from [Default] with one `with…` per field; each refuses a wait that is not above zero with
 * [com.ditchoom.http.WaitOutOfRange].
 *
 * | Wait | Default | Others |
 * |---|---|---|
 * | [head] | 30 s | nginx `client_header_timeout` 60 s; Go `ReadHeaderTimeout` none |
 * | [content] | 60 s | nginx `client_body_timeout` 60 s; Go none between bytes |
 * | [write] | 60 s | nginx `send_timeout` 60 s; Go none between writes |
 * | [idle] | 2 min | nginx `keepalive_timeout` 75 s; Go `IdleTimeout` none |
 *
 * Netty has none of its own: its `IdleStateHandler` is told each.
 */
@ExperimentalHttpApi
public class ServerWaits private constructor(
    /**
     * How long a request's head may take, from its first byte until it is whole. Past it HTTP/1.1 answers 408 and closes, HTTP/2 ends the
     * connection (any frame that has begun counts there, not a head alone), and HTTP/3 resets the one stream.
     */
    public val head: Deadline,
    /**
     * How long a request's content may go without a byte arriving while it is owed. Past it a handler's read ends:
     * [com.ditchoom.outcome.DeadlinePassed] on HTTP/2 and HTTP/3, where a read to the content's end says [com.ditchoom.outcome.End.Lost], and the
     * handler may still answer. HTTP/1.1 can read nothing behind such content: it answers 408, when there is no answer yet, and closes, which ends
     * every read with [com.ditchoom.outcome.End.Lost]. A shorter policy of one read is kept, a longer one is not. A tunnel has no request content and
     * no limit from here.
     */
    public val content: Deadline,
    /**
     * How long a client may take nothing of what waits to be sent to it. Past it HTTP/3 resets the stream; HTTP/2 resets the stream whose window
     * the client does not open, and ends the connection when nothing at all is taken; HTTP/1.1 ends the connection. How long one write of a handler
     * may wait in all is not here: that is the write policy of the `TransportConfig`, which on HTTP/3 stands in for this wait when it is set.
     */
    public val write: Deadline,
    /**
     * How long a connection may carry no request, from its start or from the end of its last one, before the server ends it in order: HTTP/1.1
     * closes, HTTP/2 and HTTP/3 say GOAWAY first. A WebTransport session, a tunnel and a stream still open are requests.
     */
    public val idle: Deadline,
) {
    public fun withHead(wait: Deadline): ServerWaits = ServerWaits(positiveWait(wait), content, write, idle)

    public fun withHead(wait: Duration): ServerWaits = withHead(Deadline.Within(wait))

    public fun withContent(wait: Deadline): ServerWaits = ServerWaits(head, positiveWait(wait), write, idle)

    public fun withContent(wait: Duration): ServerWaits = withContent(Deadline.Within(wait))

    public fun withWrite(wait: Deadline): ServerWaits = ServerWaits(head, content, positiveWait(wait), idle)

    public fun withWrite(wait: Duration): ServerWaits = withWrite(Deadline.Within(wait))

    public fun withIdle(wait: Deadline): ServerWaits = ServerWaits(head, content, write, positiveWait(wait))

    public fun withIdle(wait: Duration): ServerWaits = withIdle(Deadline.Within(wait))

    override fun toString(): String = "ServerWaits(head=$head, content=$content, write=$write, idle=$idle)"

    public companion object {
        /** The table above. */
        public val Default: ServerWaits =
            ServerWaits(Deadline.Within(30.seconds), Deadline.Within(60.seconds), Deadline.Within(60.seconds), Deadline.Within(2.minutes))
    }
}
