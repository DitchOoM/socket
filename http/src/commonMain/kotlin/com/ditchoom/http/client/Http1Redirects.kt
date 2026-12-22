package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Later
import com.ditchoom.http.valueText
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectReplyBase
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.call.ReplaySafety

/**
 * The pooled HTTP/1.1 client of one origin as a hop of the redirect follower: the request goes through an [Exchange] like any generated
 * call (so interceptors, the pool and the evidence limits apply), and the answer comes with the fields of its head, which the typed
 * result drops for a non-2xx. The reply's content is what the client keeps: a 2xx's whole content (bounded by `maxContentBytes`, one
 * copy out of the connection's memory), a 3xx's or other non-2xx's evidence (as far as the evidence limits keep it).
 */
internal class Http1RedirectHop(
    private val http: Http,
) : RedirectHop {
    override suspend fun send(request: RedirectRequest): Outcome<RedirectReply> {
        val method = request.method
        val route = Route(method, if (method.isIdempotent) ReplaySafety.Safe else ReplaySafety.Unsafe)
        val exchange = http.begin(route)
        exchange.path(request.url.target.text)
        val again = request.content is RedirectContent.Again
        var contentType = "application/octet-stream"
        for (i in 0 until request.fields.size) {
            val name = request.fields.name(i)
            if (isReserved(name.text)) continue
            if (name.text.equals(FieldNames.ContentType.text, ignoreCase = true) && again) {
                contentType = request.fields.valueText(i)
                continue
            }
            exchange.header(name, request.fields.valueText(i))
        }
        val content = request.content
        if (content is RedirectContent.Again) {
            val start = content.content.position()
            try {
                exchange.body(Bodies.bytes(contentType), content.content)
                return answered(exchange.readHeaded(Bodies.Bytes))
            } finally {
                content.content.position(start)
            }
        }
        return answered(exchange.readHeaded(Bodies.Bytes))
    }

    private fun isReserved(name: String): Boolean =
        name.equals(FieldNames.Host.text, ignoreCase = true) ||
            name.equals(FieldNames.ContentLength.text, ignoreCase = true) ||
            name.equals(FieldNames.TransferEncoding.text, ignoreCase = true) ||
            name.equals(FieldNames.Connection.text, ignoreCase = true) ||
            name.equals(FieldNames.KeepAlive.text, ignoreCase = true)

    private fun answered(headed: Headed): Outcome<RedirectReply> {
        val fields =
            when (val kept = headed.head) {
                is HeadKept.Of -> kept.fields
                HeadKept.None -> FieldList(BufferFactory.managed())
            }
        return headed.outcome.fold(
            ok = { body ->
                Outcome.ok(
                    Http1Reply(
                        ResponseHead(Status(headed.code), HttpVersion.Http11, fields),
                        Http1Content.Whole(body as ReadBuffer),
                        fields,
                    ),
                )
            },
            no = { failure ->
                when (failure) {
                    is Refused ->
                        Outcome.ok(
                            Http1Reply(
                                ResponseHead(failure.status, HttpVersion.Http11, fields),
                                Http1Content.Kept(failure.evidence.copy()),
                                fields,
                            ),
                        )
                    is Later ->
                        Outcome.ok(
                            Http1Reply(
                                ResponseHead(failure.status, HttpVersion.Http11, fields),
                                Http1Content.Kept(failure.evidence.copy()),
                                fields,
                            ),
                        )
                    else -> {
                        fields.release()
                        Outcome.failed(failure)
                    }
                }
            },
        )
    }
}

/** What an HTTP/1.1 reply holds of the content: all of a success's, or what the evidence limits kept of another answer's. */
internal sealed interface Http1Content {
    class Whole(
        val bytes: ReadBuffer,
    ) : Http1Content

    class Kept(
        val evidence: Evidence,
    ) : Http1Content
}

/** An answer of the pooled HTTP/1.1 client: its head, and its content as [Http1Content]. The content was read when it arrived. */
internal class Http1Reply(
    override val head: ResponseHead,
    val content: Http1Content,
    private val fields: FieldList,
) : RedirectReplyBase() {
    override suspend fun discardContent(bound: ByteCount) = Unit

    override fun releaseResponse() {
        fields.release()
        if (content is Http1Content.Whole) content.bytes.freeIfNeeded()
    }
}
