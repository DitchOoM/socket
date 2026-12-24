package com.ditchoom.http.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.LossKind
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

/** One piece of a recorded answer's body, as the client read it: its [size] and when it came, [at] after the request was made. */
@ExperimentalHttpApi
@Value
class BodyPiece(
    val size: Int,
    val at: Duration,
)

/** How a recorded answer ended. */
@ExperimentalHttpApi
sealed interface AnswerEnd {
    /** The peer finished it in order. */
    data object Whole : AnswerEnd

    /** It never came whole: what was heard of it before, if anything, is the answer's. */
    sealed interface Cut : AnswerEnd

    /** The path was lost for [why]. */
    @Value
    class Lost(
        val why: LossKind,
    ) : Cut

    /** The path was lost for [why], and the same dial fails again: the peer said that it will refuse, or this side refused what it was asked. */
    @Value
    class LostForGood(
        val why: LossKind,
    ) : Cut

    /** The path was reset. */
    data object Reset : Cut

    /** The server closed the connection before the answer was whole. */
    data object Closed : Cut

    /** The app gave the call up (its own time limit, a screen that closed): the server had not finished, and nobody heard the rest. */
    data object GivenUp : Cut
}

/** What a recorded call came to: an answer ([RecordedHttpResponse]), whole or cut, or none ([NoHttpAnswer]). */
@ExperimentalHttpApi
sealed interface RecordedAnswer {
    /** How it ended. */
    val end: AnswerEnd
}

/** No head came for the call, and it ended as [end] says. */
@ExperimentalHttpApi
@Value
class NoHttpAnswer(
    override val end: AnswerEnd.Cut,
) : RecordedAnswer

/**
 * What the peer answered: the [status], the [fields] of its head and the [body]. [pieces] are the reads of the body in order, with their
 * times (none when it came as one), and [end] how the answer ended: [AnswerEnd.Whole], or a loss that cut it after [body].
 */
@ExperimentalHttpApi
@Value
class RecordedHttpResponse(
    val status: Int,
    val fields: List<HttpField>,
    val body: HttpBody,
    val pieces: List<BodyPiece>,
    override val end: AnswerEnd,
) : RecordedAnswer {
    /** An answer that came whole, as one piece. */
    constructor(status: Int, fields: List<HttpField>, body: HttpBody) : this(status, fields, body, emptyList(), AnswerEnd.Whole)
}

/**
 * One call of a recorded app, decoded from the bytes of the file by the protocol's own client: what it asked, what it was answered,
 * and how long the answer [took] (from the request's turn to the end of the response, or of the wait for one). [number] counts the calls of the file from zero;
 * [at] is when the app made it, from the first call.
 */
@ExperimentalHttpApi
@Value
class HttpExchange(
    val number: Int,
    val at: Duration,
    val took: Duration,
    val request: RecordedHttpRequest,
    val response: RecordedAnswer,
)
