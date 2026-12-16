@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reply

/**
 * How an HTTP request call is written into a recording and read back, the same for every version: the method, the target,
 * the version, the fields, then the content's pieces as text. A client's operation says what it asked with [describe]; a protocol's
 * session rebuilds it with [read].
 */
@ExperimentalHttpApi
public object HttpCalls {
    /** Writes [head] and the content [pieces] into [into] as a call of [kind]. */
    public fun describe(
        into: CallBuilder,
        kind: String,
        head: RequestHead,
        pieces: List<String> = emptyList(),
    ) {
        writeHead(into, kind, head, pieces.size)
        for (piece in pieces) into.text(piece)
    }

    /**
     * Writes [head] and one content piece, [content] from its position to its limit (copied, so any bytes), as a call of
     * [kind]; no piece when [pieces] is 0.
     */
    public fun describe(
        into: CallBuilder,
        kind: String,
        head: RequestHead,
        content: ReadBuffer,
        pieces: Int,
    ) {
        writeHead(into, kind, head, pieces)
        if (pieces > 0) into.content(content)
    }

    private fun writeHead(
        into: CallBuilder,
        kind: String,
        head: RequestHead,
        pieces: Int,
    ) {
        into.kind(kind).text(head.method.token).text(head.target.text)
        into.number(head.fields.size.toLong()).number(pieces.toLong()).number(head.version.major * 10L + head.version.minor)
        for (i in 0 until head.fields.size) {
            val value = head.fields.value(i)
            into.text(head.fields.name(i).text).text(value.readText(value.remaining()))
        }
    }

    /** The byte parts of a [describe]d call that are its content pieces (the body), after the method, the target and the fields: what a scrub overwrites. */
    public fun contentParts(parts: CallParts): IntRange {
        if (parts.numberCount < 2) return IntRange.EMPTY
        val first = 2 + 2 * parts.number(0).toInt()
        return first until parts.partCount
    }

    /** The request a [describe]d call asked, its fields copied into memory from [factory], and its content pieces. */
    public fun read(
        parts: CallParts,
        factory: BufferFactory,
    ): RecordedRequest {
        val fields = parts.number(0).toInt()
        val pieces = parts.number(1).toInt()
        val version = HttpVersion.of(parts.number(2).toInt() / 10, parts.number(2).toInt() % 10)
        val list = FieldList(factory)
        for (i in 0 until fields) list.add(FieldName(parts.textOf(2 + 2 * i)), parts.textOf(3 + 2 * i))
        val head = RequestHead(Method(parts.textOf(0)), RequestTarget(parts.textOf(1)), version, list)
        return RecordedRequest(head, List(pieces) { parts.textOf(2 + 2 * fields + it) })
    }

    /** The content of a [read] request: its [pieces] as text, each from [factory], then the end. [RequestContent.None] for none. */
    public fun content(
        pieces: List<String>,
        factory: BufferFactory,
    ): RequestContent {
        if (pieces.isEmpty()) return RequestContent.None
        var next = 0
        var finished = false
        return RequestContent { out ->
            while (next < pieces.size) {
                val text = pieces[next]
                val buffer = factory.allocate(maxOf(1, text.length * 3).bytes)
                buffer.writeText(text)
                buffer.resetForRead()
                val segments = byteSegmentsOfChunk(buffer)
                if (out.piece(segments) != Put.Taken) {
                    segments.close()
                    return@RequestContent
                }
                next++
            }
            if (!finished && out.finish(Fields.Empty) == Put.Taken) finished = true
        }
    }
}

/** A request read back from a recording: its head and the content pieces it sent. */
@ExperimentalHttpApi
public class RecordedRequest(
    public val head: RequestHead,
    public val pieces: List<String>,
)

/**
 * Takes a response as a replay's answer: its status, how many fields, how many content bytes, and how it ended. It keeps
 * nothing of the content, and gives each piece back.
 */
@ExperimentalHttpApi
public class AnsweredBy<H : ReceivedHead>(
    private val finished: (String) -> Unit,
) : ResponseEvents<H> {
    private val heads = ArrayList<String>()
    private var bytes = 0L

    override fun head(response: H) {
        heads += "${response.status.code} with ${response.fields.size} fields"
    }

    override fun piece(content: ByteSegments) {
        bytes += content.size.inWholeBytes
        content.close()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        finished("${heads.joinToString(", ")}, $bytes content bytes, ended $end")
    }
}

/**
 * An HTTP request as a session's operation, the same for HTTP/1.1 and HTTP/2: it hands [head] and its content [pieces] to
 * [send] (a client machine's own `send`) when the session runs it, and answers [reply] with how the response went (its status,
 * its fields, its content size, how it ended), or with why it ended before. It saves itself as a call of [kind].
 */
@ExperimentalHttpApi
public class HttpCall<H : ReceivedHead>(
    private val kind: String,
    private val head: RequestHead,
    private val pieces: List<String>,
    private val memory: BufferFactory,
    private val reply: Reply<Any>,
    private val send: (RequestHead, RequestContent, ResponseEvents<H>) -> Any,
) : Op() {
    override fun save(into: CallBuilder): Unit = HttpCalls.describe(into, kind, head, pieces)

    override fun run(now: Nanos) {
        val _ = send(head, HttpCalls.content(pieces, memory), AnsweredBy<H> { text -> val _ = reply.ok(text) })
    }

    override fun settled(outcome: OpResult): Unit = Unit

    override fun ended(end: Failure) {
        val _ = reply.failed(end)
    }
}
