@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Origin
import com.ditchoom.http.Status
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What a server of a test ([serveHttp]) does with one request: answer it ([Response]), say nothing, or hang up. */
@ExperimentalHttpApi
sealed interface CannedAnswer {
    /** An answer: made with [CannedAnswer.of] or [CannedAnswer.text], and changed by what follows. */
    @ExperimentalHttpApi
    @Value
    class Response internal constructor(
        internal val status: Status,
        internal val fields: List<HttpField>,
        internal val body: HttpBody,
        internal val wait: Duration,
        internal val ends: AnswerEnds,
        internal val pieces: List<Piece> = emptyList(),
    ) : CannedAnswer {
        /** This answer with the field [name]: [value] added. Its length is written by the server. */
        fun withField(
            name: FieldName,
            value: String,
        ): Response = Response(status, fields + HttpField(name.text, value), body, wait, ends, pieces)

        /** This answer [wait] after the request came, on the test's clock. */
        fun after(wait: Duration): Response = Response(status, fields, body, wait, ends, pieces)

        /** This answer without its content: the head says how long it is, then the connection is lost. The client's call is `Incomplete`. */
        fun cutAfterHead(): Response = Response(status, fields, body, wait, AnswerEnds.CutAfter(0, LossKind.NetworkGone), pieces)

        /**
         * This answer's content as [pieces], the way a stream or a download comes: each piece [Piece.after] its pause since the one before, the
         * first since the request plus [after], all on the test's clock. The head comes with the first piece. The head's length is the whole of
         * the pieces, so [cutAfterPieces] makes a download that breaks in the middle. The content this answer had is replaced.
         */
        fun streamed(vararg pieces: Piece): Response = Response(status, fields, body, wait, ends, pieces.toList())

        /**
         * This answer broken after the first [count] of its [streamed] pieces: the client has the head and those pieces, then the connection is
         * lost, and its call is `Incomplete` with what arrived. [count] at or above the number of pieces breaks nothing.
         */
        fun cutAfterPieces(count: Int): Response =
            Response(status, fields, body, wait, AnswerEnds.CutAfter(count, LossKind.NetworkGone), pieces)

        /** What the server serves: this answer, its [pieces] as one body and the times they come at, if it has any. */
        internal fun recorded(): RecordedHttpResponse {
            if (pieces.isEmpty()) return RecordedHttpResponse(status.code, fields, body)
            val held = pieces.map { it.text.toReadBuffer() }
            val total = held.sumOf { it.remaining() }
            val content = BufferFactory.managed().allocate(total.bytes)
            for (piece in held) content.write(piece.slice())
            content.resetForRead()
            var at = wait
            val timed =
                pieces.indices.map { i ->
                    at += pieces[i].after
                    BodyPiece(held[i].remaining(), at)
                }
            return RecordedHttpResponse(
                status.code,
                fields,
                if (total ==
                    0
                ) {
                    HttpBody.Empty
                } else {
                    HttpBody.Held(content)
                },
                timed,
                AnswerEnd.Whole,
            )
        }
    }

    /** A piece of a [Response.streamed] answer: [text], coming [after] the pause since the piece before it. */
    @ExperimentalHttpApi
    @Value
    class Piece(
        val text: String,
        val after: Duration = Duration.ZERO,
    )

    /** The request is never answered: for the app's own time limit. */
    data object Silence : CannedAnswer

    /** The connection ends without an answer: the client's call is `NoResponse`. */
    data object HangsUp : CannedAnswer

    companion object {
        /** An answer with [status] and no content. */
        fun of(status: Status): Response = Response(status, emptyList(), HttpBody.Empty, Duration.ZERO, AnswerEnds.AsRecorded)

        /** An answer with [status] and [content], typed [contentType]. */
        fun of(
            status: Status,
            content: ReadBuffer,
            contentType: String,
        ): Response {
            val body = if (content.hasRemaining()) HttpBody.Held(content) else HttpBody.Empty
            return Response(status, listOf(HttpField(FieldNames.ContentType.text, contentType)), body, Duration.ZERO, AnswerEnds.AsRecorded)
        }

        /** An answer with the text [content]. */
        fun text(
            content: String,
            status: Status = Status.Ok,
            contentType: String = "text/plain",
        ): Response = of(status, content.toReadBuffer(), contentType)
    }
}

/** The server [serveHttp] started: what it was asked. */
@ExperimentalHttpApi
class CannedServer internal constructor() {
    private val asked = AtomicReference<List<RecordedHttpRequest>>(emptyList())

    /** The requests that came whole, in order. */
    val requests: List<RecordedHttpRequest> get() = asked.load()

    internal fun came(request: RecordedHttpRequest) {
        while (true) {
            val was = asked.load()
            if (asked.compareAndSet(was, was + request)) return
        }
    }
}

/** A test's own answers, each request noted at [server] first. */
private class CannedAnswers(
    override val authority: String,
    private val server: CannedServer,
    private val said: (RecordedHttpRequest) -> CannedAnswer,
) : Answers {
    override fun answer(asked: RecordedHttpRequest): Reply {
        server.came(asked)
        return when (val answer = said(asked)) {
            CannedAnswer.Silence -> Reply.Silence
            CannedAnswer.HangsUp -> Reply.HangsUp
            is CannedAnswer.Response ->
                Reply.With(
                    Answer(Answer.NO_CALL, answer.recorded(), answer.wait, answer.ends),
                )
        }
    }

    override fun giveBack(number: Int) = Unit
}

/**
 * An HTTP server at [origin] on this network, for a test that needs no recording: [answer] is asked for each request that came whole. HTTP/1.1;
 * TLS is accepted and not simulated, as everywhere on this network.
 *
 * ```kotlin
 * fun anEmptyShopSaysSo(): TestResult =
 *     runTest {
 *         val net = FakeNetwork(this)
 *         val server = net.serveHttp(Origin.Https("api.shop.example")) { CannedAnswer.of(Status.NotFound) }
 *         val http = net.httpClient(ConnectionScope(backgroundScope, net.config()))
 *         assertIs<HttpResult.ClientError.NotFound>(http.get("https://api.shop.example/orders", Bodies.Text))
 *         assertEquals("GET /orders", server.requests.single().line())
 *     }
 * ```
 */
@ExperimentalHttpApi
fun FakeNetwork.serveHttp(
    origin: Origin,
    answer: (RecordedHttpRequest) -> CannedAnswer,
): CannedServer {
    val server = CannedServer()
    val answers = CannedAnswers(origin.authority.text, server, answer)
    host(origin.host.certificateHost) {
        val on = ServingOn(config(), this) { connection, _ -> launch { connection.close() } }
        launch {
            val _ =
                bindTcp(BindTo.anyAddress(Port(origin.port.number)), ServerTls.Plaintext, config = config()) {
                    serve { HttpServing(answers, on, BufferFactory.managed(), this).serve() }
                }
        }
    }
    return server
}
