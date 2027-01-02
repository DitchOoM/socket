@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.testkit.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.file.reader
import com.ditchoom.file.write
import com.ditchoom.file.writer
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.copy
import com.ditchoom.io.queue
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** What a client heard of one call to a server under test, whichever HTTP version carried it. */
public sealed interface Heard {
    /** The server answered: its final [status], the [body] it sent and the [trailers] that ended it. */
    @Value
    public class Answer(
        public val status: Int,
        public val body: String,
        public val trailers: List<Pair<String, String>> = emptyList(),
    ) : Heard {
        override fun toString(): String = "Answer($status, body=$body, trailers=$trailers)"
    }

    /** The server cut the exchange with the protocol's [code] instead of answering. */
    @Value
    public class Cut(
        public val code: Long,
    ) : Heard {
        override fun toString(): String = "Cut(0x${code.toString(16)})"
    }
}

/** What a row's handler throws to end its exchange. */
private class HandlerFailed : Exception()

/** A client of the server under test: one call at a time, over one connection that goes on after a call was cut. */
public interface ServerClient {
    public suspend fun call(
        method: Method,
        path: String,
        body: String = "",
    ): Heard

    /** Asks for [path] and runs [block] once the head of the answer came, with none of its content read: the server's windows are not given back. */
    public suspend fun <T> unread(
        path: String,
        block: suspend UnreadAnswer.() -> T,
    ): T
}

/** An answer whose head came and whose content waits. */
public interface UnreadAnswer {
    /** Reads it to its end. */
    public suspend fun read(): Heard

    /** Gives it up, which the server hears as [ServerRig.cancelCode]. */
    public suspend fun reset()
}

/** A version's server and the client that calls it, bound to loopback (or a scripted link): the part of the contract that is not shared. */
public interface ServerRig {
    /** The version a response head names. */
    public val version: HttpVersion

    /** The wire code a handler that threw is cut with (INTERNAL_ERROR in HTTP/2, `H3_INTERNAL_ERROR` in HTTP/3). */
    public val internalErrorCode: Long

    /** The wire code a client that gives an answer up resets it with (CANCEL in HTTP/2, `H3_REQUEST_CANCELLED` in HTTP/3). */
    public val cancelCode: Long

    /** What the server counts its bounds on. Virtual, in a rig that runs the rows of a bound that passes. */
    public val clock: Clock

    /** Where one-shot content is built: the connection's memory kind (QUIC sends from native memory). */
    public val memory: BufferFactory

    /** Serves [onRequest] and runs [block] against it; the server is gone when it returns. */
    public suspend fun <T> serving(
        onRequest: suspend ServerExchange.() -> Responded,
        block: suspend ServerClient.() -> T,
    ): T
}

/**
 * What every server on the shared lane does, the same rows in every HTTP version (`ServerExchange`, `Responded`): the whole, head-only and
 * streamed answers and what each came to, a request's content reaching its handler, a second answer being refused, trailers ending a
 * response, a handler that threw ending only its own exchange, and an interim head before the final one. A version's tests make one with
 * its [ServerRig] and call each row from a test of the same name.
 */
public class HttpServerContract(
    private val rig: ServerRig,
) {
    /**
     * [ServerRig.serving], held open until every handler it ran has returned. A rig ends its server when the client's block returns, and a
     * server that ends cancels a handler whose exchange is over: a HEAD answer is over at its head, so a handler's streamed writes after it
     * (or the line after its last `respond`) may never run, and a row that awaits what they set would wait for ever. The block is the
     * client's part of the row; what a handler records is complete when the block returns.
     */
    private suspend fun <T> serving(
        onRequest: suspend ServerExchange.() -> Responded,
        block: suspend ServerClient.() -> T,
    ): T {
        val running = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        return rig.serving({
            val returned = CompletableDeferred<Unit>()
            running.trySend(returned)
            try {
                onRequest()
            } finally {
                returned.complete(Unit)
            }
        }) {
            val result = block()
            while (true) running.tryReceive().getOrNull()?.await() ?: break
            result
        }
    }

    private fun head(status: Int = 200): ResponseHead = ResponseHead(Status(status), rig.version, Fields.Empty)

    private fun text(value: String): ReadBuffer {
        val buffer = rig.memory.allocate(value.length.coerceAtLeast(1).bytes)
        buffer.writeText(value, Utf8.Strict)
        buffer.resetForRead()
        return buffer
    }

    private fun Heard.answer(): Heard.Answer =
        when (this) {
            is Heard.Answer -> this
            is Heard.Cut -> fail("expected an answer, heard $this")
        }

    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { fail("failed: $it") })

    private fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("succeeded with $it") }, { it })

    public suspend fun aWholeAnswerIsSentAndSaysHowManyBytesWentOut() {
        val responded = CompletableDeferred<Responded>()
        serving({ respond(head(), text("hello")).also { responded.complete(it) } }) {
            val heard = call(Method.Get, "/whole").answer()
            assertEquals(200, heard.status)
            assertEquals("hello", heard.body)
        }
        assertEquals(5L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    public suspend fun aHeadOnlyAnswerEndsTheResponseWithItsHead() {
        val responded = CompletableDeferred<Responded>()
        serving({ respond(head(204)).also { responded.complete(it) } }) {
            val heard = call(Method.Get, "/none").answer()
            assertEquals(204, heard.status)
            assertEquals("", heard.body)
        }
        assertEquals(0L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    public suspend fun aStreamedAnswerIsEndedByTheReturnOfItsBlock() {
        val responded = CompletableDeferred<Responded>()
        serving({
            respond(head()) {
                write { writeText("ab") }.value()
                write { writeText("cd") }.value()
            }.also { responded.complete(it) }
        }) {
            val heard = call(Method.Get, "/streamed").answer()
            assertEquals("abcd", heard.body)
        }
        assertEquals(4L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    /**
     * `queue` returns once the message is in our queue, not once it left: when it is the last thing the block does, the end of the response
     * must still follow every byte of it.
     */
    public suspend fun aStreamedAnswerThatEndsWithAQueuedMessageIsComplete() {
        serving({
            respond(head()) {
                write { writeText("ab") }.value()
                queue("cd", TwoLetters).value()
            }
        }) {
            assertEquals("abcd", call(Method.Get, "/codec-last").answer().body)
        }
    }

    private object TwoLetters : Codec<String> {
        override val wireSize: WireSize = WireSize.exact(2.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: String,
            context: EncodeContext,
        ) {
            buffer.writeText(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): String = buffer.readText(2)
    }

    public suspend fun aRequestsContentReachesItsHandler() {
        serving({
            val seen = StringBuilder()
            request.body.readEach { seen.append(readString()) }
            respond(head(), text(seen.toString()))
        }) {
            assertEquals("payload", call(Method.Post, "/echo", "payload").answer().body)
        }
    }

    public suspend fun theRequestsHeadIsWhatTheClientSent() {
        val seen = CompletableDeferred<Pair<Method, String>>()
        serving({
            assertIs<RequestAuthority.Named>(request.authority)
            seen.complete(request.head.method to request.head.target.toString())
            respond(head())
        }) {
            call(Method.Put, "/a/b?c=d").answer()
        }
        assertEquals(Method.Put to "/a/b?c=d", seen.await())
    }

    /** The short forms of an answer say the status alone: the version is the request's. */
    public suspend fun anAnswerNeedsOnlyItsStatus() {
        serving({
            when (request.head.target.toString()) {
                "/none" -> respond(Status.NoContent)
                "/whole" -> respond(Status.Created, text("whole"))
                else -> respond(Status.Ok) { write { writeText("piece by piece") }.value() }
            }
        }) {
            assertEquals(204, call(Method.Get, "/none").answer().status)
            assertEquals("whole", call(Method.Get, "/whole").answer().body)
            assertEquals("piece by piece", call(Method.Get, "/streamed").answer().body)
        }
    }

    public suspend fun aSecondAnswerIsRefusedAndTheFirstOneStands() {
        val second = CompletableDeferred<Responded>()
        serving({
            val first = respond(head(), text("one"))
            second.complete(respond(head(), text("two")))
            first
        }) {
            assertEquals("one", call(Method.Get, "/twice").answer().body)
        }
        assertIs<Responded.AlreadyAnswered>(second.await())
    }

    public suspend fun trailersEndTheResponseAfterItsBody() {
        serving({
            respond(head()) {
                write { writeText("body") }.value()
                val trailers = FieldList(rig.memory)
                trailers.add(FieldName("x-done"), "yes")
                closeWrite(trailers).value()
            }
        }) {
            val heard = call(Method.Get, "/trailers").answer()
            assertEquals("body", heard.body)
            assertEquals(listOf("x-done" to "yes"), heard.trailers)
        }
    }

    public suspend fun aHandlerThatThrewEndsOnlyItsOwnExchange() {
        serving({
            if (request.head.target.toString() == "/boom") throw HandlerFailed()
            respond(head(), text("fine"))
        }) {
            val cut = call(Method.Get, "/boom")
            assertEquals(rig.internalErrorCode, assertIs<Heard.Cut>(cut).code)
            assertEquals("fine", call(Method.Get, "/after").answer().body)
        }
    }

    public suspend fun anInterimHeadIsWrittenBeforeTheFinalAnswer() {
        val interim = CompletableDeferred<Outcome<Unit, Failure>>()
        serving({
            interim.complete(interim(head(103)))
            respond(head(), text("final"))
        }) {
            assertEquals("final", call(Method.Get, "/early").answer().body)
        }
        interim.await().value()
    }

    /** An interim head after the final one is the caller's mistake, and answers at once however the response went on. */
    public suspend fun anInterimHeadAfterTheAnswerIsRefused() {
        val refused = CompletableDeferred<Failure>()
        serving({
            val answered = respond(head(), text("final"))
            refused.complete(interim(head(103)).failure())
            answered
        }) {
            assertEquals("final", call(Method.Get, "/late").answer().body)
        }
        val failure = refused.await()
        assertTrue(failure is StatusNotAllowedHere, "an interim head after the answer is refused: $failure")
    }

    public suspend fun aFinalStatusIsNotAnInterimHead() {
        val refused = CompletableDeferred<Failure>()
        serving({
            refused.complete(interim(head(200)).failure())
            respond(head(), text("still answers"))
        }) {
            assertEquals("still answers", call(Method.Get, "/wrong").answer().body)
        }
        val failure = refused.await()
        assertTrue(failure is StatusNotAllowedHere, "a final status as an interim head is refused: $failure")
    }

    /**
     * HEAD (RFC 9110 section 9.3.2): the handler runs as it would for GET and its content is dropped; the client hears the head and no
     * content. One-shot content is dropped and the answer is [Responded.Sent] with no content bytes.
     */
    public suspend fun aHeadRequestRunsItsHandlerAndItsContentIsDropped() {
        val responded = CompletableDeferred<Responded>()
        serving({ respond(head(), text("hello")).also { responded.complete(it) } }) {
            val heard = call(Method.Head, "/head").answer()
            assertEquals(200, heard.status)
            assertEquals("", heard.body)
        }
        assertEquals(0L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    /** HEAD, streamed: every write of the handler is taken and dropped (none fails), and the block's return ends the response. */
    public suspend fun aHeadRequestsStreamedWritesAreTakenAndDropped() {
        val writes = CompletableDeferred<List<Outcome<Unit, Failure>>>()
        val responded = CompletableDeferred<Responded>()
        serving({
            respond(head()) {
                val seen = listOf(write { writeText("ab") }, write { writeText("cd") })
                writes.complete(seen)
            }.also { responded.complete(it) }
        }) {
            val heard = call(Method.Head, "/head-streamed").answer()
            assertEquals(200, heard.status)
            assertEquals("", heard.body)
        }
        writes.await().forEach { it.value() }
        assertIs<Responded.Sent>(responded.await())
    }

    /**
     * 204 and 304 carry no content (RFC 9110 sections 15.3.5, 15.4.5): content given to one is the handler's mistake, refused as
     * `NotSent(LengthMismatch(0, n))` with nothing written, and the handler may answer again.
     */
    public suspend fun contentGivenToAStatusWithoutContentIsRefused() {
        val refused = Channel<Responded>(Channel.UNLIMITED)
        serving({
            val code =
                request.head.target
                    .toString()
                    .removePrefix("/none-")
                    .toInt()
            refused.send(respond(head(code), text("x")))
            respond(head(code))
        }) {
            for (code in listOf(204, 304)) {
                val heard = call(Method.Get, "/none-$code").answer()
                assertEquals(code, heard.status)
                assertEquals("", heard.body)
            }
        }
        for (code in listOf(204, 304)) {
            val why = assertIs<Responded.NotSent>(refused.receive()).why
            assertTrue(
                why is LengthMismatch && why.declared == 0L && why.sent == 1L,
                "$code with content is refused as LengthMismatch(0, 1): $why",
            )
        }
    }

    /** The same for a streamed answer: its write fails with `LengthMismatch(0, n)`, the response ends with its head and the connection goes on. */
    public suspend fun contentWrittenToAStatusWithoutContentFailsItsWrite() {
        val refusedWrites = Channel<Failure>(Channel.UNLIMITED)
        val responded = Channel<Responded>(Channel.UNLIMITED)
        serving({
            if (request.head.target.toString() == "/after") {
                respond(head(), text("fine"))
            } else {
                val code =
                    request.head.target
                        .toString()
                        .removePrefix("/none-")
                        .toInt()
                respond(head(code)) { refusedWrites.send(write { writeText("xy") }.failure()) }.also { responded.send(it) }
            }
        }) {
            for (code in listOf(204, 304)) {
                val heard = call(Method.Get, "/none-$code").answer()
                assertEquals(code, heard.status)
                assertEquals("", heard.body)
            }
            assertEquals("fine", call(Method.Get, "/after").answer().body)
        }
        for (code in listOf(204, 304)) {
            val why = refusedWrites.receive()
            assertTrue(
                why is LengthMismatch && why.declared == 0L && why.sent == 2L,
                "$code write is refused as LengthMismatch(0, 2): $why",
            )
            assertEquals(0L, assertIs<Responded.Sent>(responded.receive()).bytes.inWholeBytes)
        }
    }

    /** The content of an answer is a [com.ditchoom.io.ByteOut] as any other: [ByteOutContract]'s writes, each taken whole and heard once. */
    public suspend fun everyWriteIntoTheAnswerLeavesItsBufferAtItsLimit() =
        heardAsSent(Written(Method.Get, 200) { ByteOutContract(this).everyWriteLeavesItsBufferAtItsLimit() })

    /** [ByteOutContract]'s copies into the content of an answer. */
    public suspend fun everyCopyIntoTheAnswerMovesEachByteOnce() =
        heardAsSent(Written(Method.Get, 200) { ByteOutContract(this).everyCopyMovesEachByteOnce() })

    /** HEAD: what is dropped was taken all the same, so a handler that reads the position of its buffer runs as it would for GET. */
    public suspend fun whatIsDroppedOfAnAnswerToAHeadRequestWasTaken() =
        heardAsSent(
            Written(Method.Head, 200) { ByteOutContract(this).everyWriteLeavesItsBufferAtItsLimit().let { "" } },
            Written(Method.Head, 200) { ByteOutContract(this).everyCopyMovesEachByteOnce().let { "" } },
        )

    /** 204, and an answer whose content was ended: a write is refused, never thrown at, and its buffer is as it was. */
    public suspend fun aWriteTheAnswerRefusesLeavesItsBufferAsItWas() {
        val refused: suspend ServerResponseBody.() -> String = {
            ByteOutContract(this).aWriteThatIsRefusedLeavesItsBufferAsItWas()
            ""
        }
        heardAsSent(
            Written(Method.Get, 204, refused),
            Written(Method.Get, 200) {
                closeWrite().value()
                assertEquals<Failure>(End.WeFinished, write { writeText("late") }.failure(), "a write after our end")
                refused()
            },
        )
    }

    /** One exchange: [write] makes the streamed answer and says what it sent. */
    private class Written(
        val method: Method,
        val status: Int,
        val write: suspend ServerResponseBody.() -> String,
    )

    /** Each of [exchanges] on one connection: the client hears what its handler sent, all of it, once. */
    private suspend fun heardAsSent(vararg exchanges: Written) {
        val asked = exchanges.iterator()
        val written = Channel<Result<String>>(Channel.UNLIMITED)
        serving({
            val exchange = asked.next()
            // cancellation-ok: the test's own answer, which what is cancelled becomes too
            respond(head(exchange.status)) { written.send(runCatching { exchange.write(this) }) }
        }) {
            for (exchange in exchanges) {
                val heard = call(exchange.method, "/written")
                // First what the handler found: a cut the client heard is only what came of it.
                val sent = written.receive().getOrThrow()
                assertEquals(sent.length, heard.answer().body.length, "bytes heard")
                assertEquals(sent, heard.answer().body)
            }
        }
    }

    /** The content of a request is a [com.ditchoom.io.ByteIn] as any other: what one read leaves of it is the next one's ([ByteInContract]). */
    public suspend fun whatAReadOfTheRequestLeavesIsTheNextReads() {
        val payload = numbered(ECHOED)
        val read = CompletableDeferred<Result<Unit>>()
        serving({
            // cancellation-ok: the test's own answer, which what is cancelled becomes too
            read.complete(runCatching { ByteInContract(request.body).whatABlockLeavesIsTheNextReads(payload) })
            respond(head())
        }) { call(Method.Post, "/parts", payload) }
        read.await().getOrThrow()
    }

    /** One exchange whose streamed answer [write] makes: what it says it sent, and what the client heard. */
    private suspend fun answering(
        method: Method,
        status: Int,
        write: suspend ServerResponseBody.() -> String,
    ): Pair<String, Heard.Answer> {
        val written = CompletableDeferred<Result<String>>()
        // cancellation-ok: the test's own answer, which what is cancelled becomes too
        val heard = serving({ respond(head(status)) { written.complete(runCatching { write() }) } }) { call(method, "/written") }
        // First what the handler found: a cut the client heard is only what came of it.
        return written.await().getOrThrow() to heard.answer()
    }

    /**
     * A copy into the answer ([copy]) sends every byte of its source once and counts it once, whatever the source hands over at a time
     * (nothing, one chunk, several, a file's reads) and whether or not the head declares a length: a body that leaves the position of the
     * buffer it was lent where it was would be lent the same bytes again.
     */
    public suspend fun aCopyIntoTheAnswerSendsEveryByteOnce() {
        val rows = CopySource.entries.flatMap { listOf(it to false, it to true) }
        val asked = rows.withIndex().iterator()
        val copied = Channel<Outcome<ByteCount, Failure>>(Channel.UNLIMITED)
        // By row, not in the order handlers return: a handler's return is not ordered by the client's next call.
        val responded = rows.map { CompletableDeferred<Responded>() }
        serving({
            val (row, asking) = asked.next()
            val (source, lengthDeclared) = asking
            val head = if (lengthDeclared) headOfLength(source.text.length) else head()
            respond(head) { copied.send(source.reading { copy(it, this@respond) }) }.also { responded[row].complete(it) }
        }) {
            for ((source, lengthDeclared) in rows) {
                val row = "$source, length declared: $lengthDeclared"
                val heard = call(Method.Get, "/copy").answer()
                assertEquals(source.text.length, heard.body.length, "$row: bytes heard")
                assertEquals(source.text, heard.body, row)
                assertEquals(
                    source.text.length
                        .toLong(),
                    copied.receive().value().inWholeBytes,
                    "$row: what the copy counted",
                )
            }
        }
        for ((row, asking) in rows.withIndex()) {
            val (source, lengthDeclared) = asking
            assertEquals(
                source.text.length
                    .toLong(),
                assertIs<Responded.Sent>(responded[row].await()).bytes.inWholeBytes,
                "$source, length declared: $lengthDeclared: what was sent",
            )
        }
    }

    /** The same from the request's own content, as an echo does. */
    public suspend fun aCopyOfTheRequestIntoTheAnswerEchoesItOnce() {
        val payload = numbered(ECHOED)
        val copied = CompletableDeferred<Outcome<ByteCount, Failure>>()
        serving({
            val from = request.body
            respond(head()) { copied.complete(copy(from, this)) }
        }) {
            val heard = call(Method.Post, "/copy", payload).answer()
            assertEquals(payload.length, heard.body.length, "bytes heard")
            assertEquals(payload, heard.body)
        }
        assertEquals(payload.length.toLong(), copied.await().value().inWholeBytes)
    }

    /** HEAD: the copy runs to its source's end, as it would for GET, and nothing of it is sent. */
    public suspend fun aCopyIntoTheAnswerToAHeadRequestRunsToItsEnd() {
        val copied = CompletableDeferred<Outcome<ByteCount, Failure>>()
        serving({ respond(head()) { copied.complete(CopySource.Chunks.reading { copy(it, this@respond) }) } }) {
            assertEquals("", call(Method.Head, "/copy").answer().body)
        }
        assertEquals(
            CopySource.Chunks.text.length
                .toLong(),
            copied.await().value().inWholeBytes,
        )
    }

    private fun headOfLength(length: Int): ResponseHead {
        val fields = FieldList(rig.memory)
        fields.add(FieldNames.ContentLength, length.toString())
        return ResponseHead(Status(200), rig.version, fields)
    }

    /** Where a copy's bytes come from. */
    private enum class CopySource(
        vararg val chunks: String,
    ) {
        Nothing,
        OneChunk(numbered(39_421)),
        Chunks("a", numbered(20_000), "", numbered(5)),
        File(numbered(150_000)),
        ;

        val text: String = chunks.joinToString("")

        suspend fun reading(use: suspend (ByteIn) -> Outcome<ByteCount, Failure>): Outcome<ByteCount, Failure> {
            if (this == File) {
                val path = FilePath.of("/copied").fold({ it }, { fail("not a path: $it") })
                val files = FakeFileSystem().system
                files.write(path) { writer().write { writeText(text) } }.fold({ }, { fail("the file was not written: $it") })
                return files.read(path) { use(reader()) }
            }
            val source = MemoryByteIn()
            for (chunk in chunks) source.sends(chunk)
            source.finish()
            return use(source)
        }
    }

    /**
     * A streamed answer's end vouches for all of it ([com.ditchoom.io.SendStream.closeWrite]): the finish one coroutine asks for while another
     * one's long write still waits comes after the whole write.
     */
    public suspend fun aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() =
        eachShape({ shape ->
            coroutineScope {
                val writing = async(start = CoroutineStart.UNDISPATCHED) { long('a', shape) }
                closeWrite().value()
                writing.await().value()
            }
        }) { assertWhole(listOf('a'), it.answer()) }

    /**
     * A write that was cancelled, wherever it was by then, and the return of the block: the client hears all of it, or nothing of it (it was
     * cancelled with no byte out, and an answer without it is whole), or a cut. Never a part and a clean end.
     */
    public suspend fun aFinishAfterACancelledWriteNeverEndsAPartOfAnAnswer() =
        eachShape({ shape ->
            coroutineScope {
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { long('a', shape).fold({ }, { }) }
                writing.cancelAndJoin()
            }
        }) {
            when (it) {
                is Heard.Answer -> if (it.body.isNotEmpty()) assertWhole(listOf('a'), it)
                is Heard.Cut -> Unit
            }
        }

    /**
     * A write cancelled behind another one, wherever it was by then: on a slow machine the other one is out before it begins, so a part of it
     * may be out. A clean end follows whole writes only, the other one's always among them; a part ends with a cut.
     */
    public suspend fun aWriteCancelledBehindAnotherLeavesNothingOfItself() =
        eachShape({ shape ->
            coroutineScope {
                val before = async(start = CoroutineStart.UNDISPATCHED) { long('a', shape) }
                launch(start = CoroutineStart.UNDISPATCHED) { long('b', shape).fold({ }, { }) }.cancelAndJoin()
                before.await().value()
            }
        }) {
            when (it) {
                is Heard.Answer -> assertWhole(if ('b' in it.body) listOf('a', 'b') else listOf('a'), it)
                is Heard.Cut -> Unit
            }
        }

    /** Two coroutines write the answer at once: neither write is cut in two by the other. */
    public suspend fun twoLongWritesDoNotMix() =
        eachShape({ shape ->
            coroutineScope { for (letter in "ab") launch(start = CoroutineStart.UNDISPATCHED) { long(letter, shape).value() } }
        }) { assertWhole(listOf('a', 'b'), it.answer()) }

    /**
     * A write's bound is its own ([ByteOutContract.aBoundThatPassesIsTheCallsOwn]), whatever bound the server has for a client that reads
     * nothing; and the answer goes on after it: what is written once the client reads follows what went before, and the end is clean.
     */
    public suspend fun aWriteWhoseBoundPassesAnswersItAndTheAnswerGoesOn() {
        val written = CompletableDeferred<Result<String>>()
        serving({
            respond(head()) {
                // cancellation-ok: the test's own answer, which what is cancelled becomes too
                written.complete(runCatching { ByteOutContract(this).aBoundThatPassesIsTheCallsOwn(rig.clock) })
                write { writeText("and on") }.value()
            }
        }) {
            unread("/held") {
                val sent = written.await().getOrThrow() + "and on"
                val heard = read().answer()
                assertEquals(sent.length, heard.body.length, "bytes heard")
                assertEquals(sent, heard.body)
            }
        }
    }

    /** A write that found room for a part of it only, then none until its bound passed: the client hears a cut, never the part and a clean end. */
    public suspend fun aWriteWhoseBoundPassesPartWayNeverEndsAPartOfAnAnswer() {
        val failures = Channel<Outcome<Unit, Failure>>(Channel.UNLIMITED)
        val shapes = MessageShape.entries.iterator()
        serving({
            val shape = shapes.next()
            respond(head()) { failures.send(writeMessage('a', MORE_THAN_HELD.bytes, shape, Deadline.Within(3.seconds))) }
        }) {
            for (shape in MessageShape.entries) {
                unread("/$shape") {
                    val why = failures.receive().failure()
                    assertTrue(why is DeadlinePassed, "$shape: a write whose bound passed part way answers its bound, not $why")
                    when (val heard = read()) {
                        is Heard.Answer -> assertEquals("", heard.body, "$shape: a clean end came after a part")
                        is Heard.Cut -> Unit
                    }
                }
            }
        }
    }

    /** The client gives the answer up under a write that waits: the write, and each one after it, says that the peer reset it, with its code. */
    public suspend fun aWriteUnderAnAnswerTheClientGaveUpSaysSo() {
        val held = CompletableDeferred<Result<String>>()
        val failures = Channel<Failure>(Channel.UNLIMITED)
        val responded = CompletableDeferred<Responded>()
        serving({
            respond(head()) {
                // cancellation-ok: the test's own answer, which what is cancelled becomes too
                held.complete(runCatching { ByteOutContract(this).aBoundThatPassesIsTheCallsOwn(rig.clock) })
                repeat(2) { failures.send(write { writeText("nobody reads this") }.failure()) }
            }.also { responded.complete(it) }
        }) {
            unread("/given-up") {
                held.await().getOrThrow()
                reset()
                repeat(2) {
                    val why = failures.receive()
                    assertTrue(why is End.PeerReset, "write $it answers the client's reset, not $why")
                    assertEquals(rig.cancelCode, assertIs<WireCode>(why.code).wire, "the code of write $it")
                }
            }
        }
        assertEquals(rig.cancelCode, assertIs<WireCode>(assertIs<Responded.Reset>(responded.await()).code).wire)
    }

    /** One exchange for each way a message is handed over, on one connection: [write] streams the answer, [heard] judges what came. */
    private suspend fun eachShape(
        write: suspend ServerResponseBody.(MessageShape) -> Unit,
        heard: (Heard) -> Unit,
    ) {
        val shapes = MessageShape.entries.iterator()
        serving({
            val shape = shapes.next()
            respond(head()) { write(shape) }
        }) {
            for (shape in MessageShape.entries) heard(call(Method.Get, "/$shape"))
        }
    }

    private suspend fun ServerResponseBody.long(
        letter: Char,
        shape: MessageShape,
    ): Outcome<Unit, Failure> = writeMessage(letter, LONG.bytes, shape)

    private fun assertWhole(
        letters: List<Char>,
        heard: Heard.Answer,
    ) {
        assertEquals(letters.size * LONG, heard.body.length, "the answer ended clean after a part")
        letters.forEachIndexed { at, letter ->
            assertTrue((at * LONG until (at + 1) * LONG).all { heard.body[it] == letter }, "the write of $letter is whole")
        }
    }

    private companion object {
        /** More than the windows a stream begins with, so its write waits part way. */
        const val LONG = 1024 * 1024

        /** More than a client's window and a server's queue hold of one answer. */
        const val MORE_THAN_HELD = 2 * LONG

        /** More than one read of a request's content lends. */
        const val ECHOED = 100_000

        /** [length] characters that say where they are, so a part that is missing, doubled or moved is seen. */
        fun numbered(length: Int): String =
            buildString(length + 8) {
                while (this.length < length) append(this.length).append(' ')
                setLength(length)
            }
    }
}
