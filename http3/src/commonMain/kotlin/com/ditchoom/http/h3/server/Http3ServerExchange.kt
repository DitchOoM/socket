@file:OptIn(com.ditchoom.io.InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.asFailure
import com.ditchoom.http.server.ClippedSends
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.http.server.headWithLength
import com.ditchoom.http.server.noContentFor
import com.ditchoom.http.trailersNotSent
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.ThrownFailures
import com.ditchoom.io.asTransferFailed
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration

/**
 * One request of an HTTP/3 server and the answer to it: the [ServerExchange] every HTTP version shares, and what only an HTTP/3 request
 * has. A handler returns the [Responded] its answer gave. A handler that throws has its stream reset with `H3_INTERNAL_ERROR`, never the
 * connection; one that is cancelled, with `H3_REQUEST_CANCELLED`.
 *
 * `request.head` carries the method, the target (`:path`) and the regular fields, and `request.authority` the host the request is for; the
 * pseudo-header that is part of neither is [scheme] (RFC 9114 section 4.3.1).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
public interface Http3ServerExchange : ServerExchange {
    /** The request's `:scheme`. */
    public val scheme: Scheme

    /**
     * Answers with no response: the stream's sending side is reset with [code] (an HTTP/3 code of [com.ditchoom.http.h3.Http3ErrorCode], e.g. `QuicAppErrorCode(Http3ErrorCode.REQUEST_REJECTED)`,
     * which tells the client the request was not processed and is safe to send again), and the request's receiving side is stopped with it. The first end wins.
     */
    public suspend fun reset(code: QuicAppErrorCode): Responded
}

/** The exchange a handler is called with: the request stream's request and response, under the shared lane's verbs. */
@ExperimentalHttpApi
@ExperimentalIoApi
@OptIn(InternalSocketApi::class)
internal class H3ServerExchange(
    private val http3Request: Http3ServerRequest,
    internal val response: Http3ServerResponse,
    private val writePolicy: Deadline,
    private val memory: BufferFactory,
) : Http3ServerExchange {
    override val request: ServerRequest get() = http3Request
    override val scheme: Scheme get() = http3Request.scheme

    override suspend fun respond(
        head: ResponseHead,
        body: @IoDsl suspend ServerResponseBody.() -> Unit,
    ): Responded {
        if (head.status.code < 200) return refused(head)
        return response.answeredOr {
            try {
                response.sendHeaders(head.status, head.fields)
            } catch (e: Http3TransportException) {
                return Responded.NotSent(e.asFailure())
            }
            val content = H3ResponseBody(response, writePolicy, memory, ContentClip.of(http3Request.head.method, head))
            try {
                content.body()
                // What is queued is written before the end of the response, never after it. An answer that lost some of it has no clean end.
                content.flushOwed().fold({ }, { return response.endUnfinished(it) })
            } finally {
                content.sends.close()
            }
            // The block's return ends the response; a block that closed it itself changes nothing.
            response.finish()
        }
    }

    override suspend fun respond(
        head: ResponseHead,
        content: ReadBuffer,
    ): Responded {
        if (head.status.code < 200) return refused(head)
        val size = content.remaining()
        when (ContentClip.of(http3Request.head.method, head)) {
            // Nothing is written and the answer is not used up: the handler may answer again.
            ContentClip.Refuse -> if (size > 0) return Responded.NotSent(noContentFor(size.toLong()))
            // The head it would have for GET, with the length when it is known; the content is not read and stays the caller's.
            ContentClip.Drop -> {
                val sent = headWithLength(head, size.toLong(), memory)
                try {
                    return response.send(sent.head.status, sent.head.fields)
                } finally {
                    sent.release()
                }
            }
            ContentClip.Pass -> Unit
        }
        return response.send(head.status, head.fields, content)
    }

    override suspend fun respond(head: ResponseHead): Responded {
        if (head.status.code < 200) return refused(head)
        return response.send(head.status, head.fields)
    }

    // A final answer is not an interim head: nothing of it is written (RFC 9114 section 4.1).
    private fun refused(head: ResponseHead): Responded = Responded.NotSent(StatusNotAllowedHere(head.status))

    override suspend fun interim(head: ResponseHead): Outcome<Unit, InterimNotSent> = response.interim(head.status, head.fields)

    override suspend fun reset(code: QuicAppErrorCode): Responded = response.reset(code.value)

    override fun toString(): String = "Http3ServerExchange(${http3Request.scheme}://${http3Request.authority})"
}

/** The HTTP/3 response of [this] exchange, with the verbs the shared lane has no name for (`sendHeaders`, `writeBody`, `finish`, `reset` with a raw code): for the wire tests of this module. */
internal val Http3ServerExchange.h3Response: Http3ServerResponse get() = (this as H3ServerExchange).response

/** The content of a streamed response: DATA frames on the request stream, written under QUIC's flow control. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class H3ResponseBody(
    private val response: Http3ServerResponse,
    override val writePolicy: Deadline,
    memory: BufferFactory,
    clip: ContentClip,
) : ServerResponseBody {
    private val route = Frames(response)
    val sends: ChunkedSends =
        object : ChunkedSends(route, route, { memory }) {
            // What is queued leaves with no caller waiting: a client that reads nothing is given up as the server says.
            override val owedWait: Deadline get() = writePolicy
        }

    // A response to HEAD or with a status that forbids content never carries what the handler writes: its sends are clipped.
    override val scopedSends: ScopedSends = if (clip === ContentClip.Pass) sends else ClippedSends(sends, clip)

    /** Waits until every write already made was written to the stream: a message is in the link's queue when `queue` returns. */
    suspend fun flushOwed(): Outcome<Unit, TransferFailed> {
        val owed = sends.flushed(Deadline.UntilClosed)
        return if (owed is Failure) Outcome.failed(transferFailed(owed)) else Outcome.Ok
    }

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        flushOwed().fold({ response.endOf(response.finish()) }, { Outcome.failed(it) })

    override suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent> =
        flushOwed().fold(
            { response.endOf(response.finish(trailers)).fold({ Outcome.Ok }, { Outcome.failed(trailersNotSent(it)) }) },
            { Outcome.failed(trailersNotSent(it)) },
        )

    /** Each write is the DATA frames of its bytes; the stream's own flow control is the wait. */
    private class Frames(
        private val response: Http3ServerResponse,
    ) : WriteRoute,
        ThrownFailures {
        override val clock: Clock get() = response.clock

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) {
            stillOpen()
            // The last call, so that a write the stream takes at once has no frame of this function.
            return response.writeBody(bytes, deadline)
        }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            stillOpen()
            return response.writeBody(buffers, deadline)
        }

        /** A write after the end answers that end, as every stream's does. */
        private fun stillOpen() = response.ifOver { throw Over(response.endOf(it).fold({ End.WeFinished }, { why -> why })) }

        override fun failure(thrown: Throwable): TransferFailed =
            when {
                thrown is Over -> thrown.why
                thrown is Http3TransportException -> thrown.asFailure()
                else -> throw thrown
            }

        /** The answer was over before the write: carried from the write to its failure. */
        private class Over(
            val why: TransferFailed,
        ) : Exception()
    }
}

/** How the answer ended, as a close of the response's write side says it: ok when the whole response went out, else the end it came to. */
@OptIn(InternalHttpApi::class)
internal fun Responded.ended(): Outcome<Unit, TransferFailed> =
    when (this) {
        is Responded.Sent -> Outcome.Ok
        is Responded.SentNoAck -> Outcome.failed(why.asTransferFailed())
        is Responded.NotSent -> Outcome.failed(why.asTransferFailed())
        is Responded.Reset -> Outcome.failed(End.WeReset(code))
        is Responded.AlreadyAnswered -> first.ended()
    }
