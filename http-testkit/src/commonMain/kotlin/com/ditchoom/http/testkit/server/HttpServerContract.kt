@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.testkit.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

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
}

/** A version's server and the client that calls it, bound to loopback (or a scripted link): the part of the contract that is not shared. */
public interface ServerRig {
    /** The version a response head names. */
    public val version: HttpVersion

    /** The wire code a handler that threw is cut with (INTERNAL_ERROR in HTTP/2, `H3_INTERNAL_ERROR` in HTTP/3). */
    public val internalErrorCode: Long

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

    private fun <T> Outcome<T>.value(): T = fold({ it }, { fail("failed: $it") })

    private fun <T> Outcome<T>.failure(): Failure = fold({ fail("succeeded with $it") }, { it })

    public suspend fun aWholeAnswerIsSentAndSaysHowManyBytesWentOut() {
        val responded = CompletableDeferred<Responded>()
        rig.serving({ respond(head(), text("hello")).also { responded.complete(it) } }) {
            val heard = call(Method.Get, "/whole").answer()
            assertEquals(200, heard.status)
            assertEquals("hello", heard.body)
        }
        assertEquals(5L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    public suspend fun aHeadOnlyAnswerEndsTheResponseWithItsHead() {
        val responded = CompletableDeferred<Responded>()
        rig.serving({ respond(head(204)).also { responded.complete(it) } }) {
            val heard = call(Method.Get, "/none").answer()
            assertEquals(204, heard.status)
            assertEquals("", heard.body)
        }
        assertEquals(0L, assertIs<Responded.Sent>(responded.await()).bytes.inWholeBytes)
    }

    public suspend fun aStreamedAnswerIsEndedByTheReturnOfItsBlock() {
        val responded = CompletableDeferred<Responded>()
        rig.serving({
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
     * A codec write returns once its bytes are owed, not once they left: when it is the last thing the block does, the end of the response
     * must still follow every byte of it.
     */
    public suspend fun aStreamedAnswerWhoseLastWriteIsACodecWriteIsComplete() {
        rig.serving({
            respond(head()) {
                write { writeText("ab") }.value()
                write("cd", TwoLetters).value()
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
        rig.serving({
            val seen = StringBuilder()
            request.body.readEach { seen.append(readString()) }
            respond(head(), text(seen.toString()))
        }) {
            assertEquals("payload", call(Method.Post, "/echo", "payload").answer().body)
        }
    }

    public suspend fun theRequestsHeadIsWhatTheClientSent() {
        val seen = CompletableDeferred<Pair<Method, String>>()
        rig.serving({
            seen.complete(request.head.method to request.head.target.toString())
            respond(head())
        }) {
            call(Method.Put, "/a/b?c=d").answer()
        }
        assertEquals(Method.Put to "/a/b?c=d", seen.await())
    }

    public suspend fun aSecondAnswerIsRefusedAndTheFirstOneStands() {
        val second = CompletableDeferred<Responded>()
        rig.serving({
            val first = respond(head(), text("one"))
            second.complete(respond(head(), text("two")))
            first
        }) {
            assertEquals("one", call(Method.Get, "/twice").answer().body)
        }
        assertIs<Responded.AlreadyAnswered>(second.await())
    }

    public suspend fun trailersEndTheResponseAfterItsBody() {
        rig.serving({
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
        rig.serving({
            if (request.head.target.toString() == "/boom") throw HandlerFailed()
            respond(head(), text("fine"))
        }) {
            val cut = call(Method.Get, "/boom")
            assertEquals(rig.internalErrorCode, assertIs<Heard.Cut>(cut).code)
            assertEquals("fine", call(Method.Get, "/after").answer().body)
        }
    }

    public suspend fun anInterimHeadIsWrittenBeforeTheFinalAnswer() {
        val interim = CompletableDeferred<Outcome<Unit>>()
        rig.serving({
            interim.complete(interim(head(103)))
            respond(head(), text("final"))
        }) {
            assertEquals("final", call(Method.Get, "/early").answer().body)
        }
        interim.await().value()
    }

    public suspend fun aFinalStatusIsNotAnInterimHead() {
        val refused = CompletableDeferred<Failure>()
        rig.serving({
            refused.complete(interim(head(200)).failure())
            respond(head(), text("still answers"))
        }) {
            assertEquals("still answers", call(Method.Get, "/wrong").answer().body)
        }
        val failure = refused.await()
        assertTrue(failure is StatusNotAllowedHere, "a final status as an interim head is refused: $failure")
    }
}
