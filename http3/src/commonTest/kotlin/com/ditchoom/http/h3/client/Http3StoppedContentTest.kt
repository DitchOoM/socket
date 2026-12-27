@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.CallEvents
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.toHttp3StreamId
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.http.testkit.client.GatedContent
import com.ditchoom.http.testkit.client.TrackedPieces
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A server that ends a request says so on two directions of its stream: a STOP_SENDING for the content, and an answer or a reset for the
 * response. They arrive in either order, and the caller hears the same thing: what the response's direction said, whatever the stop's code.
 */
class Http3StoppedContentTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    /** Which of the server's two ends the client meets first, the content's write being held until then. */
    private enum class First { TheStop, TheResponse }

    /** What the server sends for the response. */
    private enum class Response { Reset, Whole }

    /** Who sends the content. */
    private enum class Sender { Library, CallersLambda, Lane }

    private class World(
        val http3: Http3Connection,
        val wire: PushedStream,
        val request: FakeStream,
    ) {
        fun stop(code: Long) {
            request.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(code))
            checkNotNull(request.send.writeGate).complete(Unit)
        }

        fun respond(
            response: Response,
            code: Long,
        ) {
            when (response) {
                Response.Reset -> wire.resetByPeer(code)
                Response.Whole -> {
                    wire.push(H3Wire.headers(":status" to "200") + H3Wire.data(ANSWER))
                    wire.finish()
                }
            }
        }
    }

    private suspend fun CoroutineScope.world(): World {
        val wire = PushedStream()
        val request = FakeStream(0, wire)
        // The request's head goes; its content waits for room.
        request.send.gateAfterValues = 1
        request.send.writeGate = CompletableDeferred()
        val connection =
            FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming = listOf(H3Wire.control(3)),
                bidi = ArrayDeque(listOf(request)),
            )
        return World(bootstrapClient(this, connection, TransportConfig.Default.leaked()), wire, request)
    }

    private fun content(): ReadBuffer =
        BufferFactory.managed().allocate(CONTENT.length.bytes).also {
            it.writeText(CONTENT)
            it.resetForRead()
        }

    private suspend fun heard(request: suspend () -> Http3Response): String =
        try {
            val response = request()
            val body =
                response.body
                    .retainAll(1.MiB)
                    .orReturn { throw AssertionError("body: $it") }
                    .use { it.contiguous().let { all -> all.readText(all.remaining()) } }
            "${response.status.code} $body".also { response.close() }
        } catch (e: Http3StreamException) {
            val why = e.violation
            if (why is Http3Violation.StreamResetByPeer) reset(why.resetCode) else throw e
        }

    private suspend fun World.call(sender: Sender): String =
        when (sender) {
            Sender.Library ->
                heard {
                    http3.request(
                        Http3Request(Method.Post, Authority("h.test"), RequestTarget("/up"), body = Http3Content.Bytes(content())),
                    )
                }
            Sender.CallersLambda ->
                heard { http3.request(Method.Post, Authority("h.test"), RequestTarget("/up")) { write(content()).let { } } }
            Sender.Lane ->
                coroutineScope {
                    val events = SignalledCall()
                    val fields = FieldList(BufferFactory.managed()).also { it.add(FieldName("host"), "h.test") }
                    val head = RequestHead(Method.Post, RequestTarget("/up"), HttpVersion.Http3, fields)
                    val started = Http3Lane(http3, this).start(head, GatedContent(listOf(CONTENT), TrackedPieces()), events)
                    check(started == LaneStart.Started) { "$started" }
                    val end = events.ended.await()
                    val code = (end as? End.PeerReset)?.code
                    if (code is WireCode) reset(code.wire) else "${events.finalHead.await()} ${events.heard.toRun("", 0).body}"
                }
        }

    private suspend fun TestScope.outcome(
        sender: Sender,
        first: First,
        response: Response,
        code: Long,
    ): String =
        coroutineScope {
            val world = world()
            val call = async { world.call(sender) }
            world.request.send.gateReached
                .await()
            when (first) {
                First.TheStop -> {
                    world.stop(code)
                    runCurrent()
                    world.respond(response, code)
                }
                First.TheResponse -> {
                    world.respond(response, code)
                    runCurrent()
                    world.stop(code)
                }
            }
            call.await()
        }

    @Test
    fun theCallerHearsWhatTheResponsesDirectionSaidWhicheverEndCameFirst() =
        recordedTest {
            val expected = mutableListOf<String>()
            val got = mutableListOf<String>()
            for (code in listOf(Http3ErrorCode.NO_ERROR, Http3ErrorCode.INTERNAL_ERROR, Http3ErrorCode.REQUEST_CANCELLED)) {
                for (sender in Sender.entries) {
                    for (response in Response.entries) {
                        for (first in First.entries) {
                            val row = "$sender, $first first, $response, 0x${code.toString(16)}: "
                            expected += row + if (response == Response.Whole) "200 $ANSWER" else reset(code)
                            got += row +
                                try {
                                    outcome(sender, first, response, code)
                                } catch (e: Http3TransportException) {
                                    "threw $e"
                                }
                        }
                    }
                }
            }
            assertEquals(expected.joinToString("\n"), got.joinToString("\n"))
        }

    /** What a pool's call hears, in the order it came. */
    private class Told : CallEvents {
        val said = mutableListOf<String>()
        val stopped = CompletableDeferred<Unit>()
        val over = CompletableDeferred<Unit>()

        override fun started() = Unit

        override fun requestMoved() = Unit

        override fun requestLeft() {
            said += "left"
        }

        override fun requestStopped(code: EndCode) {
            said += "stopped ${(code as WireCode).wire}"
            stopped.complete(Unit)
        }

        override fun head(response: ReceivedHead) {
            said += "head ${response.status.code}"
        }

        override fun piece(content: ByteSegments) = content.close()

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            said += if (end is End.PeerReset) "reset ${(end.code as WireCode).wire}" else "$end"
            over.complete(Unit)
        }

        override fun notProcessed(why: Failure) {
            said += "not processed"
            over.complete(Unit)
        }
    }

    /** A pool's `POST` on [world], up to the write of its content, which is held. */
    private suspend fun CoroutineScope.pooled(world: World): Told {
        val told = Told()
        val fields = FieldList(BufferFactory.managed()).also { it.add(FieldName("host"), "h.test") }
        val head = RequestHead(Method.Post, RequestTarget("/up"), HttpVersion.Http3, fields)
        Http3Lane(world.http3, this).begin(head, GatedContent(listOf(CONTENT), TrackedPieces()), told).let { }
        world.request.send.gateReached
            .await()
        return told
    }

    /** The pool counts its wait for the answer from the stop, so it is told of it with its code; what ends the response after that ends the call. */
    @Test
    fun aPoolsCallHearsTheStopAndThenWhateverEndsTheResponse() =
        recordedTest {
            val code = Http3ErrorCode.INTERNAL_ERROR
            val ends =
                listOf<Pair<String, (World) -> Unit>>(
                    "reset $code" to { it.respond(Response.Reset, code) },
                    "${End.Lost(LossKind.IdleTimeout)}" to { it.wire.lose() },
                )
            for ((expected, ending) in ends) {
                val world = world()
                val told = pooled(world)
                world.stop(code)
                told.stopped.await()
                runCurrent()
                assertEquals(listOf("stopped $code"), told.said, "the stop alone does not end the call")
                ending(world)
                told.over.await()
                assertEquals(listOf("stopped $code", expected), told.said)
            }
        }

    /** `H3_REQUEST_REJECTED` says that nothing of the request was processed, so the pool may send it again: nothing more is waited for. */
    @Test
    fun aStopThatRejectsTheRequestTellsThePoolAtOnceThatItWasNotProcessed() =
        recordedTest {
            val world = world()
            val told = pooled(world)
            world.stop(Http3ErrorCode.REQUEST_REJECTED)
            runCurrent()
            assertEquals(listOf("not processed"), told.said)
        }

    /** A response that began contradicts such a stop: its own direction decides, and the request is not sent again. */
    @Test
    fun aStopThatRejectsTheRequestAfterItsAnswerBeganLeavesItToTheAnswer() =
        recordedTest {
            val world = world()
            val told = pooled(world)
            world.wire.push(H3Wire.headers(":status" to "200"))
            runCurrent()
            world.stop(Http3ErrorCode.REQUEST_REJECTED)
            told.stopped.await()
            runCurrent()
            assertEquals(listOf("head 200", "stopped ${Http3ErrorCode.REQUEST_REJECTED}"), told.said)
            world.wire.finish()
            told.over.await()
            assertEquals(listOf("head 200", "stopped ${Http3ErrorCode.REQUEST_REJECTED}", "${End.PeerFinished}"), told.said)
        }

    /** The lambda of an upload may use other streams: a stop of one of those is the lambda's failure, never this content's end. */
    @Test
    fun aStopOfAnotherStreamOutOfTheLambdaIsItsFailure() =
        recordedTest {
            val another =
                Http3TransportException(
                    Http3TransportFailure.Gone.PeerStopped(QuicStreamId(8).toHttp3StreamId(), QuicAppErrorCode(Http3ErrorCode.NO_ERROR)),
                )
            val world = world()
            val thrown =
                try {
                    world.http3.request(Method.Post, Authority("h.test"), RequestTarget("/up")) { throw another }.close()
                    null
                } catch (e: Http3TransportException) {
                    e
                }
            assertSame(another, thrown)
            assertEquals(Http3ErrorCode.INTERNAL_ERROR, world.wire.resetCode, "the server must not read cut content as whole")
        }

    private companion object {
        const val CONTENT = "content"
        const val ANSWER = "answer"

        fun reset(code: Long) = "reset 0x${code.toString(16)}"
    }
}
