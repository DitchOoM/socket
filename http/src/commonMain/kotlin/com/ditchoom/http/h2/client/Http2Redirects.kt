package com.ditchoom.http.h2.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectReplyBase
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn

/**
 * The HTTP/2 connection as a hop of the redirect follower: a request with no content is one [Http2Connection.send], one with content
 * is [Http2Connection.open] and its content written from where it starts. The connection reaches one origin; the follower asks for
 * another hop when a redirect leaves it.
 */
@OptIn(ExperimentalIoApi::class, InternalHttpApi::class)
internal class Http2RedirectHop(
    private val connection: Http2Connection,
) : RedirectHop {
    override suspend fun send(request: RedirectRequest): Outcome<RedirectReply> {
        val head = RequestHead(request.method, RequestTarget(request.url.target.text), HttpVersion.Http2, request.fields)
        val content = request.content
        if (content !is RedirectContent.Again) {
            val call = sentOrFailure(head)
            if (call is Failure) return Outcome.failed(call)
            return answered(call as Http2Call)
        }
        val opened = openedOrFailure(head)
        if (opened is Failure) return Outcome.failed(opened)
        val exchange = opened as Http2Exchange
        val buffer = content.content
        val start = buffer.position()
        try {
            exchange.body.write(buffer).orReturn {
                exchange.reset(H2StreamCode(H2Code.Cancel))
                return Outcome.failed(it)
            }
        } finally {
            buffer.position(start)
        }
        exchange.body.closeWrite().orReturn {
            exchange.reset(H2StreamCode(H2Code.Cancel))
            return Outcome.failed(it)
        }
        return answered(exchange)
    }

    // The suspensions are in functions of their own that answer `Any` (the value or the Failure): folding a suspend call's value-class
    // answer with a non-local return, in a function that goes on to a try, is mis-compiled when the call really switches threads
    // (Kotlin 2.4.21 and 2.5.0; CoreDefaultsCheck rule X).
    private suspend fun sentOrFailure(head: RequestHead): Any = connection.send(head).fold({ it }, { it })

    private suspend fun openedOrFailure(head: RequestHead): Any = connection.open(head).fold({ it }, { it })

    private suspend fun answered(call: Http2Call): Outcome<RedirectReply> {
        val response = call.response().orReturn { return Outcome.failed(it) }
        return Outcome.ok(Http2Reply(call, response))
    }
}

/** A response of one HTTP/2 stream: discarding reads what is left of its content within the bound, else resets the stream. */
@OptIn(ExperimentalIoApi::class, InternalHttpApi::class)
internal class Http2Reply(
    private val call: Http2Call,
    /** The response, for the caller who reads its content (valid until [close]). */
    val response: Http2Response,
) : RedirectReplyBase() {
    override val head: ResponseHead get() = response.head

    override suspend fun discardContent(bound: ByteCount) {
        var seen = 0L
        while (true) {
            var over = false
            val ended =
                response.body.read {
                    seen += remaining
                    if (seen > bound.inWholeBytes) over = true
                    skip()
                }
            if (over) {
                call.reset(H2StreamCode(H2Code.Cancel))
                return
            }
            if (ended.fold(ok = { false }, no = { true })) return
        }
    }

    override fun releaseResponse() = response.close()
}
