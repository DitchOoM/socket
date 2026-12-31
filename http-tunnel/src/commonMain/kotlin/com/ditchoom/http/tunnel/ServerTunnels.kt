@file:OptIn(com.ditchoom.io.InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.tunnel

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.ServedStream
import com.ditchoom.http.h2.server.StreamedAnswer
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/** Why [acceptTunnel] opened no tunnel. Nothing was written to the client either way. */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface TunnelNotAccepted : Failure {
    /** Your handler asked for what this exchange cannot give. */
    override val kind: FailureKind get() = FailureKind.wrongCall

    /** The request is a plain one: only an extended CONNECT (RFC 8441) or a CONNECT (RFC 9110 section 9.3.6) asks for a tunnel. */
    public data object NotATunnelRequest : TunnelNotAccepted {
        override fun toString(): String = "Failure/Tunnel/NotATunnelRequest"
    }

    /** The handler answered this exchange already; [first] is how that answer ended. */
    @Value
    public class AlreadyAnswered(
        public val first: Responded,
    ) : TunnelNotAccepted {
        override fun toString(): String = "Failure/Tunnel/AlreadyAnswered($first)"
    }
}

/**
 * Accepts the tunnel this exchange asked for (an extended CONNECT, RFC 8441 section 4, or a CONNECT, RFC 9113 section 8.5): answers 200
 * with [fields], and the request's content and the response's content become the two directions of one [TunnelStream] (the server's end:
 * what the client writes is read here). To refuse instead, answer with `respond(head)` or `reset(code)`. The handler returns
 * [H2ServedTunnelStream.ended] once it is done with the tunnel.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun Http2ServerExchange.acceptTunnel(fields: Fields = Fields.Empty): Outcome<H2ServedTunnelStream, Failure> {
    if (kind === RequestKind.Plain) return Outcome.failed(TunnelNotAccepted.NotATunnelRequest)
    return when (val answer = answerStreaming(ResponseHead(Status.Ok, HttpVersion.Http2, fields))) {
        is StreamedAnswer.Begun -> Outcome.ok(H2ServedTunnelStream(answer.stream))
        is StreamedAnswer.Already -> Outcome.failed(TunnelNotAccepted.AlreadyAnswered(answer.first))
    }
}

/**
 * [acceptTunnel], then [block] runs with the tunnel, and a block that returns closes it in order ([TunnelStream.close]); answers how the
 * stream ended. A request that asked for no tunnel is reset with PROTOCOL_ERROR. A block that throws has its stream reset with
 * INTERNAL_ERROR, as every handler that throws.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun Http2ServerExchange.serveTunnel(
    fields: Fields = Fields.Empty,
    block: suspend H2ServedTunnelStream.() -> Unit,
): Responded =
    acceptTunnel(fields).fold(
        { tunnel ->
            tunnel.block()
            tunnel.close()
            tunnel.ended()
        },
        { why ->
            when (why) {
                TunnelNotAccepted.NotATunnelRequest -> reset(H2StreamCode(H2Code.ProtocolError))
                is TunnelNotAccepted.AlreadyAnswered -> Responded.AlreadyAnswered(why.first)
                // acceptTunnel answers no other failure.
                else -> reset(H2StreamCode(H2Code.InternalError))
            }
        },
    )

/**
 * The server's end of an HTTP/2 tunnel. As the client's [H2PipeStream]: not a [com.ditchoom.io.ResettableSendStream], since RST_STREAM
 * ends both directions (RFC 9113 sections 5.1 and 6.4); [reset] is here. [close] says our finish, waits (at most the write policy, five
 * seconds) for the client's, and resets the stream when it does not come.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class H2ServedTunnelStream internal constructor(
    private val stream: ServedStream,
) : TunnelStream {
    // Not the server's readPolicy: that is a limit on a request's content, and a tunnel is quiet for as long as its two ends like.
    override val readPolicy: Deadline get() = Deadline.UntilClosed
    override val writePolicy: Deadline get() = stream.writePolicy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = stream.scopedReads

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = stream.scopedSends

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = stream.closeWrite()

    override suspend fun close() {
        try {
            orAborted {
                stream.closeWrite().fold({ }, { })
                if (!stream.awaitPeerEnd(goodbyeLimit(writePolicy))) abort()
            }
        } finally {
            stream.leave()
        }
    }

    override fun abort(): Unit = stream.reset(H2StreamCode(H2Code.Cancel))

    /** RST_STREAM([code]): both directions end at once. Never suspends; the first end wins. */
    public fun reset(code: H2StreamCode): Unit = stream.reset(code)

    /** How the stream ended (the answer the handler returns), once it did. */
    public suspend fun ended(): Responded = stream.ended()
}
