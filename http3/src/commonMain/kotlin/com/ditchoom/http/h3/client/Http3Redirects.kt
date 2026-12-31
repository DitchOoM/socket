package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.CallFailed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectReplyBase
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.responseLost
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlin.concurrent.atomics.AtomicInt

/**
 * The HTTP/3 connection as a hop of the redirect follower: one [Http3Connection.request] on a fresh stream, its buffered content (when
 * the redirect needs it again) read from where it starts. The connection reaches one origin; the follower asks for another hop when a
 * redirect leaves it. The exceptions a request throws are the call's [End.Threw], as interceptors see them.
 */
internal class Http3RedirectHop(
    private val connection: Http3Connection,
) : RedirectHop {
    override suspend fun send(request: RedirectRequest): Outcome<RedirectReply, CallFailed> {
        val body =
            when (val content = request.content) {
                is RedirectContent.Again -> Http3Content.Bytes(content.content)
                RedirectContent.None, RedirectContent.Once -> Http3Content.None
            }
        val http3 =
            Http3Request(request.method, request.url.origin.authority, request.url.target, request.url.origin.scheme, request.fields, body)
        return when (body) {
            Http3Content.None -> sent(http3)
            is Http3Content.Bytes -> {
                val start = body.content.position()
                try {
                    sent(http3)
                } finally {
                    body.content.position(start)
                }
            }
        }
    }

    private suspend fun sent(request: Http3Request): Outcome<RedirectReply, CallFailed> =
        try {
            Outcome.ok(Http3Reply(connection.request(request)))
        } catch (e: Http3TransportException) {
            Outcome.failed(responseLost(End.Threw(e)))
        } catch (e: Http3StreamException) {
            Outcome.failed(responseLost(End.Threw(e)))
        }
}

/** A response of one HTTP/3 request stream: discarding reads what is left within the bound, else cancels the request. */
internal class Http3Reply(
    /** The response, for the caller who reads its content (valid until [close]). */
    val response: Http3Response,
) : RedirectReplyBase() {
    private val released = AtomicInt(0)

    override val head: ResponseHead = ResponseHead(response.status, HttpVersion.Http3, response.headers)

    override suspend fun discardContent(bound: ByteCount) {
        var seen = 0L
        while (true) {
            var over = false
            val read =
                response.body.read {
                    seen += remaining
                    if (seen > bound.inWholeBytes) over = true
                    skip()
                }
            if (over) {
                if (released.compareAndSet(0, 1)) response.cancel()
                return
            }
            if (read.fold(ok = { false }, no = { true })) return
        }
    }

    override fun releaseResponse() {
        if (released.compareAndSet(0, 1)) response.close()
    }
}
