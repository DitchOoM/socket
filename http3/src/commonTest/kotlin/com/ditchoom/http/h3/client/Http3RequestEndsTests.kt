@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Authority
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.QuicStream
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * However a request over HTTP/3 ends, both directions of its stream end with it: our own by a FIN or a reset, the server's by its FIN, its
 * reset or our stop. After each ending both directions of the stream are over.
 */
class Http3RequestEndsTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private class Thrown : RuntimeException()

    /** One connection whose server is [wire] on its only request stream. */
    private class World(
        scope: CoroutineScope,
        private val on: CoroutineDispatcher,
    ) {
        val wire = PushedStream()
        val stream = FakeStream(0, wire)
        private val bidi = ArrayDeque<QuicStream>(listOf(stream))
        private val connection =
            FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming = flowOf(H3Wire.control(3)),
                bidi = bidi,
                dispatcher = on,
            )
        private val scope = CoroutineScope(scope.coroutineContext + on)

        suspend fun http3(): Http3Connection = bootstrapClient(scope, connection, TransportConfig.Default.leaked().withEndWork(on))

        /** The server's end of its direction, if it said one. */
        var serverEnded = false

        /** Which directions of the request's stream are open still. */
        fun leftOpen(): List<String> {
            if (bidi.isNotEmpty()) return emptyList()
            val open = ArrayList<String>()
            if (!wire.finished && wire.resetCode == null) open += "the request's direction"
            if (!serverEnded && wire.stopCode == null) open += "the response's direction"
            return open
        }
    }

    private fun get() = Http3Request(Method.Get, Authority("h.test"), RequestTarget("/"))

    private suspend fun TestScope.afterwards(request: suspend TestScope.(World, Http3Connection) -> Unit): List<String> {
        val world = World(backgroundScope, StandardTestDispatcher(testScheduler))
        val http3 = world.http3()
        request(world, http3)
        runCurrent()
        return world.leftOpen()
    }

    private val none = emptyList<String>()

    @Test
    fun aResponseClosedWithItsBodyHalfRead() =
        recordedTest {
            val left =
                afterwards { world, http3 ->
                    world.wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("first"))
                    val response = http3.request(get())
                    response.body.read { readString() }.let { }
                    response.close()
                }
            assertEquals(none, left)
        }

    @Test
    fun aResponseReadToItsEndIsNotStopped() =
        recordedTest {
            val left =
                afterwards { world, http3 ->
                    world.wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("all"))
                    world.wire.finish()
                    world.serverEnded = true
                    val response = http3.request(get())
                    response.body.readEach { }.let { }
                    response.close()
                    assertEquals(null, world.wire.stopCode, "a response that came whole needs no stop")
                    assertEquals(null, world.wire.resetCode, "a request that went whole needs no reset")
                }
            assertEquals(none, left)
        }

    @Test
    fun aRequestWhoseHeadCannotBeWritten() =
        recordedTest {
            val left =
                afterwards { world, http3 ->
                    world.stream.send.refuseWith = NeverThis.TooLarge(2.bytes, 1.bytes)
                    assertFailsWith<Http3TransportException> { http3.request(get()) }.let { }
                }
            assertEquals(none, left)
        }

    @Test
    fun aRequestCancelledAsItsHeadWaitsForRoom() =
        recordedTest {
            val left =
                afterwards { world, http3 ->
                    world.stream.send.gateAfterValues = 0
                    world.stream.send.writeGate = CompletableDeferred()
                    val call = async { http3.request(get()) }
                    world.stream.send.gateReached
                        .await()
                    call.cancel()
                    call.join()
                }
            assertEquals(none, left)
        }

    @Test
    fun aRequestWhoseAnswerDoesNotComeInTime() =
        recordedTest {
            val left =
                afterwards { world, http3 ->
                    world.wire.goesQuiet()
                    assertFailsWith<Http3TransportException> { http3.request(get()) }.let { }
                }
            assertEquals(none, left)
        }

    /** Where a call's application throws at what the lane tells it. */
    private enum class ThrowsAt { Head, Piece }

    private class Throwing(
        private val at: ThrowsAt,
    ) : CallEvents {
        val ended = CompletableDeferred<End>()

        override fun started() = Unit

        override fun requestMoved() = Unit

        override fun requestLeft() = Unit

        override fun requestStopped(code: EndCode) = Unit

        override fun notProcessed(why: Failure) = error("processed: $why")

        override fun head(response: ReceivedHead) {
            if (at == ThrowsAt.Head) throw Thrown()
        }

        override fun piece(content: ByteSegments) {
            content.close()
            throw Thrown()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            ended.complete(end)
        }
    }

    /** Content whose writer never has more to give. */
    private object NeverReady : MessageContent {
        override fun writeTo(out: ContentOutlet) = Unit
    }

    @Test
    fun aCallWhoseEventsThrow() =
        recordedTest {
            for (at in ThrowsAt.entries) {
                for (content in listOf(MessageContent.None, NeverReady)) {
                    val left =
                        afterwards { world, http3 ->
                            val lane = Http3Lane(http3, backgroundScope, Scheme.Https)
                            val events = Throwing(at)
                            val fields = FieldList(BufferFactory.managed()).also { it.add(FieldName("host"), "h.test") }
                            val method = if (content === NeverReady) Method.Post else Method.Get
                            lane.begin(RequestHead(method, RequestTarget("/"), HttpVersion.Http3, fields), content, events).let { }
                            world.wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("first"))
                            events.ended.await().let { }
                        }
                    assertEquals(none, left, "$at, $content")
                }
            }
        }

    /** One request of a caller that reads the first piece and closes the response, cancelled at every step until then. */
    private suspend fun TestScope.cancelledAnywhere(request: suspend Http3Connection.() -> Http3Response): Int =
        cancelledAtEveryStep { on ->
            val world = World(backgroundScope, on)
            val http3 = world.http3()
            backgroundScope
                .launch(on) {
                    delay(GAP)
                    world.wire.push(H3Wire.headers(":status" to "200"))
                    delay(GAP)
                    world.wire.push(H3Wire.data("first"))
                }.let { }
            object : OpenCase<Unit> {
                override suspend fun open() {
                    val response = http3.request()
                    try {
                        response.body.read { readString() }.let { }
                    } finally {
                        response.close()
                    }
                }

                override suspend fun close(opened: Unit) = Unit

                override fun leftOpen(): List<String> = world.leftOpen()

                override fun endedTwice(): List<String> = emptyList()
            }
        }

    @Test
    fun aRequestCancelledAnywhere() =
        recordedTest {
            val steps = cancelledAnywhere { request(get()) }
            assertTrue(steps > 2, "$steps steps")
        }

    @Test
    fun aRequestThatWritesItsContentCancelledAnywhere() =
        recordedTest {
            val steps =
                cancelledAnywhere {
                    request(Method.Post, Authority("h.test"), RequestTarget("/")) {
                        delay(GAP)
                        delay(GAP * 2)
                    }
                }
            assertTrue(steps > 3, "$steps steps")
        }

    private companion object {
        val GAP = 3.milliseconds
    }
}
