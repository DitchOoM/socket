@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalOutcomeApi::class)

@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.ReplayedContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h1.Http1Session
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.http.h2.Http2Session
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.anotherLinkMayDo
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.play
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The calls of a recorded app, decoded: every connection of the file is played by the client machine of its own protocol (HTTP/1.1 or
 * HTTP/2) on virtual time, and each exchange is read from what that client was sent and what it made of the bytes, so nobody writes a
 * second parser. A call that failed is one too: its answer was cut, or none came ([NoHttpAnswer]). Not among them: a call whose connection
 * never came up, because the recording holds what connections did, and one that ended in a breach of the protocol.
 */
@ExperimentalHttpApi
class HttpExchanges internal constructor(
    /** The exchanges, in the order the app made them. */
    val all: List<HttpExchange>,
) {
    override fun toString(): String = "HttpExchanges(${all.size})"

    companion object {
        /**
         * The exchanges of [file]'s HTTP connections (those that speak `http1-client/1` or `http2-client/1`), each with the authority of the
         * origin its connection went to ([com.ditchoom.sansio.Origin.At]'s address), in the order they were made.
         *
         * @throws NotAnHttpConnection when a connection of [file] speaks neither.
         */
        fun of(
            file: ReadBack.Replayable,
            memory: BufferFactory = BufferFactory.managed(),
        ): HttpExchanges {
            val sink = Sink()
            val played = play(file, { connection -> Decoding(connection.protocol, addressOf(connection.origin), sink, memory) }, memory)
            played.close()
            return HttpExchanges(sink.ordered())
        }
    }
}

/** What the decoding connections tell as exchanges end. */
private class Sink {
    private val found = ArrayList<Found>()

    class Found(
        val start: Nanos,
        val took: Duration,
        val request: RecordedHttpRequest,
        val response: RecordedAnswer,
    )

    fun add(one: Found) {
        found += one
    }

    fun ordered(): List<HttpExchange> {
        val sorted = found.sortedBy { it.start.raw }
        val first = sorted.firstOrNull()?.start?.raw ?: 0L
        return sorted.mapIndexed { i, f -> HttpExchange(i, (f.start.raw - first).nanoseconds, f.took, f.request, f.response) }
    }
}

/** The protocol of one connection, as its own session makes it, with a session that tells what it sees. */
private class Decoding(
    private val protocol: String,
    private val authority: String,
    private val sink: Sink,
    private val memory: BufferFactory,
) : Protocol(protocol) {
    // The bytes are the file's, whatever the version: the scrub is not this class's business.
    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession =
        when (protocol) {
            Http1Protocol(memory).name ->
                Decoded(Http1Session(H1Settings.Default, memory), authority, sink, memory) { head, content, events ->
                    client.send(head, content, events)
                }
            Http2Protocol(memory).name ->
                Decoded(Http2Session(H2Settings.Default, Scheme.Https, memory), authority, sink, memory) { head, content, events ->
                    client.send(head, content, events)
                }
            else -> throw NotAnHttpConnection(protocol)
        }
}

/** A session of a version's own, [inner], whose replayed calls hand their response to [sink] as exchanges. */
private class Decoded<S : ProtocolSession>(
    private val inner: S,
    private val authority: String,
    private val sink: Sink,
    private val memory: BufferFactory,
    private val sender: S.(RequestHead, MessageContent, ResponseEvents<ReceivedHead>) -> Any,
) : ProtocolSession by inner {
    private val stamp = Stamp()

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Stamped(inner.machine(session, link), stamp)

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op {
        val request = HttpCalls.read(call, memory)
        return Collecting(request.head, request.hasContent, call, reply)
    }

    private inner class Collecting(
        private val head: RequestHead,
        private val contentKind: Int,
        private val call: CallParts,
        private val reply: Reply<Any>,
    ) : Op() {
        private var started = Nanos(0)
        private val upload = ArrayList<PlatformBuffer>()

        override fun save(into: CallBuilder) = HttpCalls.describe(into, "decode", head, contentKind != 0)

        override fun run(now: Nanos) {
            started = now
            val content = if (contentKind != 0) Tap(ReplayedContent(call.upload), upload, memory) else MessageContent.None
            val _ = inner.sender(head, content, Events())
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            val _ = reply.failed(end)
        }

        private inner class Events : ResponseEvents<ReceivedHead> {
            private var status = 0
            private val fields = ArrayList<HttpField>()
            private val pieces = ArrayList<PlatformBuffer>()
            private val times = ArrayList<BodyPiece>()

            override fun head(response: ReceivedHead) {
                if (response.status.code < 200) return
                status = response.status.code
                fields.clear()
                val kept = response.toHead(memory).fields
                for (i in 0 until kept.size) fields += HttpField(kept.name(i).text, kept.value(i).let { it.readText(it.remaining()) })
            }

            override fun piece(content: ByteSegments) {
                val copy = copyOf(content, memory)
                pieces += copy
                times += BodyPiece(content.size.inWholeBytes.toInt(), (stamp.now.raw - started.raw).nanoseconds)
                content.close()
            }

            override fun ended(
                end: End,
                trailers: Fields,
            ) {
                val how = answerEnd(end)
                if (how is AnswerKind.Served) {
                    sink.add(
                        Sink.Found(
                            started,
                            (stamp.now.raw - started.raw).nanoseconds,
                            RecordedHttpRequest(
                                authority,
                                head.method.token,
                                head.target.text,
                                fieldsOf(head.fields),
                                bodyOf(upload, memory),
                            ),
                            answered(how.end),
                        ),
                    )
                }
                val _ = reply.ok(end.toString())
            }

            private fun answered(end: AnswerEnd): RecordedAnswer =
                // A peer that finishes has said a status: without one the call was cut.
                if (status == 0 && end is AnswerEnd.Cut) {
                    NoHttpAnswer(end)
                } else {
                    RecordedHttpResponse(status, fields.toList(), bodyOf(pieces, memory), times.toList(), end)
                }
        }
    }
}

/** Whether an answer that began can be served again, and how it ended. */
private sealed interface AnswerKind {
    /** The answer ended as [end] says: whole, or cut. */
    class Served(
        val end: AnswerEnd,
    ) : AnswerKind

    /** An exchange nobody can serve: the peer broke the protocol, or our own code failed. */
    data object NotServed : AnswerKind
}

private fun answerEnd(end: End): AnswerKind =
    when (end) {
        is End.PeerFinished -> AnswerKind.Served(AnswerEnd.Whole)
        is End.Lost ->
            AnswerKind.Served(if (end.anotherLinkMayDo) AnswerEnd.Lost(end.why) else AnswerEnd.LostForGood(end.why))
        is End.PeerReset -> AnswerKind.Served(AnswerEnd.Reset)
        is End.PeerClosed, is End.Truncated -> AnswerKind.Served(AnswerEnd.Closed)
        is End.ByUs -> AnswerKind.Served(AnswerEnd.GivenUp)
        is End.Violated, is End.Overrun, is End.Threw -> AnswerKind.NotServed
    }

/** The latest reading of the clock any machine call was given: the time a response ended at. */
private class Stamp {
    var now: Nanos = Nanos(0)
}

private class Stamped(
    private val inner: Machine,
    private val stamp: Stamp,
) : Machine {
    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        stamp.now = now
        return inner.onBytes(input, mark, now)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        stamp.now = now
        return inner.onFlush(out, now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        stamp.now = now
        inner.onEnd(end, now)
    }
}

/** The content a replayed call offers, kept as the connection takes it. */
private class Tap(
    private val inner: MessageContent,
    private val taken: MutableList<PlatformBuffer>,
    private val memory: BufferFactory,
) : MessageContent {
    override fun writeTo(out: ContentOutlet) {
        inner.writeTo(
            object : ContentOutlet {
                override fun piece(piece: ByteSegments): Put {
                    val copy = copyOf(piece, memory)
                    val put = out.piece(piece)
                    if (put == Put.Taken) taken += copy
                    return put
                }

                override fun finish(trailers: Fields): Put = out.finish(trailers)
            },
        )
    }
}

private fun copyOf(
    segments: ByteSegments,
    memory: BufferFactory,
): PlatformBuffer {
    val copy =
        memory.allocate(
            segments.size.inWholeBytes
                .toInt()
                .coerceAtLeast(1)
                .bytes,
        )
    segments.forEachRunInPlace { copy.write(it, it.position(), it.remaining()) }
    copy.resetForRead()
    return copy
}

private fun fieldsOf(fields: Fields): List<HttpField> =
    List(fields.size) { i -> HttpField(fields.name(i).text, fields.value(i).let { it.readText(it.remaining()) }) }

/** Where a connection went, as its authority (`host:port`): empty when the file does not say. */
internal fun addressOf(origin: com.ditchoom.sansio.Origin): String =
    when (origin) {
        com.ditchoom.sansio.Origin.Unknown -> ""
        is com.ditchoom.sansio.Origin.At -> origin.address
    }

/** A connection of the file speaks [protocol], which is neither `http1-client/1` nor `http2-client/1`: [HttpExchanges] decodes only those. */
@ExperimentalHttpApi
class NotAnHttpConnection(
    val protocol: String,
) : IllegalArgumentException() {
    override fun toString(): String = "NotAnHttpConnection($protocol)"
}
