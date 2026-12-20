package com.ditchoom.http.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/** One field of a head: its [name] as the protocol spelled it and its [value]. */
@ExperimentalHttpApi
@Value
class HttpField(
    val name: String,
    val value: String,
)

/** The content of a request or a response: nothing, or the bytes that were [Held]. */
@ExperimentalHttpApi
sealed interface HttpBody {
    /** No content. */
    data object Empty : HttpBody

    /** [content] as bytes, from its position to its limit; a view is made of it each time it is read, so reading never consumes it. */
    @Value
    class Held(
        val content: ReadBuffer,
    ) : HttpBody {
        /** How many bytes. */
        val size: Int get() = content.remaining()

        /** The content, read from its start; each call gives a view of its own. */
        fun read(): ReadBuffer = content.slice()

        /** The content as UTF-8 text. */
        fun text(): String = read().let { it.readText(it.remaining()) }
    }
}

/** What the app asked of [authority] in one exchange: [method] and [target] (path and query), the [fields] of the head and the [body]. */
@ExperimentalHttpApi
@Value
class RecordedHttpRequest(
    val authority: String,
    val method: String,
    val target: String,
    val fields: List<HttpField>,
    val body: HttpBody,
) {
    /** The path of [target]: what comes before its `?`. */
    val path: String get() = target.substringBefore('?')

    /** The query of [target] as its `name=value` pairs, in order: what comes after its `?`, split at `&`. */
    val query: List<String> get() = if ('?' in target) target.substringAfter('?').split('&').filter { it.isNotEmpty() } else emptyList()

    /** The line a report names this request by: `GET /orders?page=1`. */
    fun line(): String = "$method $target"
}

/** What the peer answered: the [status], the [fields] of its head and the [body]. */
@ExperimentalHttpApi
@Value
class RecordedHttpResponse(
    val status: Int,
    val fields: List<HttpField>,
    val body: HttpBody,
)

/**
 * One call of a recorded app, decoded from the bytes of the file by the protocol's own client: what it asked, what it was answered,
 * and how long the answer [took] (from the request's turn to the end of the response). [number] counts the calls of the file from zero;
 * [at] is when the app made it, from the first call.
 */
@ExperimentalHttpApi
@Value
class HttpExchange(
    val number: Int,
    val at: Duration,
    val took: Duration,
    val request: RecordedHttpRequest,
    val response: RecordedHttpResponse,
)
