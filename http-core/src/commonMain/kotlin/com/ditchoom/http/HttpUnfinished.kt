package com.ditchoom.http

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group

/**
 * One request an HTTP client left undelivered when its connection (or the pool of its origin) ended, in the request's own
 * delivery words: whether the server can have seen it. A request the server answered, even a response cut short after its head,
 * is not listed: the head is the acknowledgement. Every HTTP version reports the same two cases, so the same retry code serves
 * HTTP/1.1, HTTP/2 and HTTP/3.
 *
 * [id] names the request on the side that made it: the client's call number on an HTTP/1.1 pool, the stream id on an HTTP/2
 * or HTTP/3 connection.
 */
@ExperimentalHttpApi
public sealed interface RequestUnfinished {
    public val id: Long

    /**
     * No byte of the request left, or the server refused it unprocessed (a GOAWAY below its stream, REFUSED_STREAM): safe to
     * send again, whatever the method.
     */
    public class NotSent(
        override val id: Long,
    ) : RequestUnfinished {
        override fun toString(): String = "NotSent($id)"
    }

    /**
     * The head, and maybe [bodySent] of the body, left and no answer came: the server may have acted on it. Send again
     * only a request that is safe to repeat.
     */
    public class SentNoAck(
        override val id: Long,
        public val bodySent: BodySent,
    ) : RequestUnfinished {
        override fun toString(): String = "SentNoAck($id, bodySent=$bodySent)"
    }
}

/** How much of a request's body a connection can say it sent when it ended. */
@ExperimentalHttpApi
public sealed interface BodySent {
    /** The connection counts a body as it hands it to the link: [bytes] left, at most. */
    public class Counted(
        public val bytes: ByteCount,
    ) : BodySent {
        override fun toString(): String = "Counted($bytes)"
    }

    /** The connection does not count a body's bytes (HTTP/3 hands them to QUIC, which does not report them back by request): only that the head left is known. */
    public object Uncounted : BodySent {
        override fun toString(): String = "Uncounted"
    }
}

/**
 * What an HTTP client left undelivered at its end, for every version: the [requests] that were not answered, each as
 * [RequestUnfinished.NotSent] or [RequestUnfinished.SentNoAck]. Only an end with something missing has one; [why] says what cut it.
 *
 * ```kotlin given="http: HttpClient"
 * when (val report = http.shutdown()) {
 *     ShutdownReport.Clean.Confirmed -> println("every call was answered")
 *     is ShutdownReport.Clean.HandedOver -> println("nothing missing; arrival of ${report.connections} connections not seen")
 *     is ShutdownReport.Incomplete ->
 *         for (left in report.unfinished) {
 *             if (left is HttpUnfinished) println("safe to send again: ${left.requests.filterIsInstance<RequestUnfinished.NotSent>()}")
 *         }
 * }
 * ```
 */
@ExperimentalHttpApi
public class HttpUnfinished
    @InternalHttpApi
    public constructor(
        override val at: Where.Link,
        override val why: UnfinishedWhy,
        public val requests: List<RequestUnfinished>,
    ) : Unfinished {
        override fun describe(out: FactWriter) {
            for (request in requests) {
                when (request) {
                    is RequestUnfinished.NotSent -> out.group("request${request.id}", Shown("NotSent")) { put("id", request.id) }
                    is RequestUnfinished.SentNoAck ->
                        out.group("request${request.id}", Shown("SentNoAck")) {
                            put("id", request.id)
                            when (val sent = request.bodySent) {
                                is BodySent.Counted -> put("bodySent", sent.bytes)
                                BodySent.Uncounted -> Unit
                            }
                        }
                }
            }
        }

        override fun toString(): String = "HttpUnfinished($at, $why, requests=${requests.size})"
    }
