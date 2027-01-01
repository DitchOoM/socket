@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.Http3Response
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A field section that waits for the encoder stream while its read ends, by a passed wait, a cancel, the response's close, a reset or the
 * connection's end, in each order the ends can come: the peer's encoder is told once that it is let go, and a read that comes after a wait or a
 * cancel is given the section.
 */
class HeldSectionTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun TestScope.config(): TransportConfig =
        TransportConfig.Default
            .leaked()
            .withClocks(testScheduler.virtualClocks())
            .withWorkers(StandardTestDispatcher(testScheduler))

    private fun TestScope.peer(vararg pieces: Pair<Duration, List<Int>>) = TimedPeer(testScheduler, pieces.toList())

    private val head = H3Wire.headers(":status" to "200")
    private val get = listOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")
    private val request = H3Wire.headers(*get.toTypedArray())

    /** HEADERS whose one field is the first entry the peer's encoder will insert. */
    private val blocked = listOf(0x01, 0x03, 0x02, 0x00, 0x80)

    /** The encoder stream's type, a table of 4096 bytes, and the entry `x: y`. */
    private val tableOpens = listOf(Http3StreamType.QPACK_ENCODER.toInt(), 0x3f, 0xe1, 0x1f)
    private val inserts = listOf(0x41, 'x'.code, 0x01, 'y'.code)

    /** How often the peer's encoder was told that the stream 0's section is let go (RFC 9204 §4.4.2). */
    private fun ScriptedPeer.cancellations(): Int = written.drop(1).count { it == 0x40 }

    private fun open(
        vararg streams: QuicIncomingStream,
        endsAfter: Duration? = null,
    ) = flow {
        for (stream in streams) emit(stream)
        if (endsAfter == null) awaitCancellation() else delay(endsAfter)
    }

    // === an answer, on a client ===

    private class Scene(
        val response: Http3Response,
        val told: ScriptedPeer,
        val reading: kotlinx.coroutines.Job,
    )

    /**
     * A response whose trailers wait for the encoder stream, which a read with a wait of 2 s is waiting for; [ends] says what comes of it, from 0 s
     * on. The connection ends at [connectionEndsAt], if it does.
     */
    private suspend fun TestScope.trailersBlocked(
        finished: Boolean,
        resetAt: Duration? = null,
        connectionEndsAt: Duration? = null,
        ends: suspend Scene.() -> Unit,
    ): ScriptedPeer {
        val config = config()
        val told = ScriptedPeer(emptyList())
        val answer =
            peer(0.seconds to head, 0.seconds to blocked).also {
                it.finAtEnd = finished
                if (resetAt != null) it.resetAtEnd = 0x77L to resetAt
            }
        val sinks =
            ArrayDeque<QuicSendStream>(
                clientUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(clientUniIds.last(), told),
            )
        val connection =
            FakeQuicConnection(
                sinks,
                incoming =
                    open(
                        H3Wire.control(3),
                        peerStream(7, peer(0.seconds to tableOpens), config.clock),
                        endsAfter = connectionEndsAt,
                    ),
                bidi = ArrayDeque(listOf(FakeStream(0, answer, config.clock))),
            )
        coroutineScope {
            val response =
                bootstrapClient(
                    this,
                    connection,
                    config,
                ).request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/")))
            val reading = launch { response.body.read(Deadline.Within(2.seconds)) { } }
            Scene(response, told, reading).ends()
            reading.cancel()
            coroutineContext.job.cancelChildren()
        }
        return told
    }

    private suspend fun TestScope.assertToldOnce(
        finished: Boolean,
        resetAt: Duration? = null,
        connectionEndsAt: Duration? = null,
        ends: suspend Scene.() -> Unit,
    ) {
        val told = trailersBlocked(finished, resetAt, connectionEndsAt, ends)
        assertEquals(1, told.cancellations(), "the encoder is told once that the section is let go: ${told.written}")
    }

    @Test
    fun aResponseClosedBeforeTheWaitPassedLetsTheSectionGoOnce() =
        recordedTest {
            for (finished in listOf(true, false)) {
                assertToldOnce(finished) {
                    delay(1.seconds)
                    response.close()
                    delay(4.seconds)
                }
            }
        }

    @Test
    fun aResponseClosedAfterTheWaitPassedLetsTheSectionGoOnce() =
        recordedTest {
            for (finished in listOf(true, false)) {
                assertToldOnce(finished) {
                    delay(3.seconds)
                    response.close()
                }
            }
        }

    @Test
    fun aResponseClosedBeforeTheWaitPassedAndResetAfterItLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = false, resetAt = 3.seconds) {
                delay(1.seconds)
                response.close()
                delay(4.seconds)
            }
        }

    @Test
    fun aResponseResetAfterTheWaitPassedAndThenClosedLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = false, resetAt = 3.seconds) {
                delay(4.seconds)
                response.close()
            }
        }

    @Test
    fun aResponseClosedBeforeTheWaitPassedAndTheConnectionEndedAfterItLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = true, connectionEndsAt = 3.seconds) {
                delay(1.seconds)
                response.close()
                delay(4.seconds)
            }
        }

    @Test
    fun aResponseClosedAfterTheWaitPassedAndTheConnectionEndedLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = true, connectionEndsAt = 3.seconds) {
                delay(4.seconds)
                response.close()
            }
        }

    @Test
    fun aResponseClosedTwiceLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = true) {
                delay(1.seconds)
                response.close()
                delay(4.seconds)
                response.close()
            }
        }

    @Test
    fun aResponseClosedAfterItsReadWasCancelledLetsTheSectionGoOnce() =
        recordedTest {
            assertToldOnce(finished = true) {
                delay(1.seconds)
                reading.cancelAndJoin()
                delay(1.seconds)
                response.close()
            }
        }

    /** A response whose trailers arrive 4 s in; a read that did not wait for them to the end, or was cancelled, leaves them for the next. */
    private suspend fun TestScope.trailersAfter4Seconds(firstRead: suspend (Http3Response) -> Unit) {
        val config = config()
        val told = ScriptedPeer(emptyList())
        val answer = peer(0.seconds to head, 0.seconds to blocked).also { it.finAtEnd = true }
        val sinks =
            ArrayDeque<QuicSendStream>(
                clientUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(clientUniIds.last(), told),
            )
        val connection =
            FakeQuicConnection(
                sinks,
                incoming = open(H3Wire.control(3), peerStream(7, peer(0.seconds to tableOpens, 4.seconds to inserts), config.clock)),
                bidi = ArrayDeque(listOf(FakeStream(0, answer, config.clock))),
            )
        coroutineScope {
            val response =
                bootstrapClient(
                    this,
                    connection,
                    config,
                ).request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/")))
            firstRead(response)
            val end = response.body.read(Deadline.Within(10.seconds)) { }
            assertEquals<Any>(End.PeerFinished, end.fold({ error("content") }, { it }))
            assertIs<Trailers.Received>(response.trailers(), "the message was not cut")
            response.close()
            coroutineContext.job.cancelChildren()
        }
        assertEquals(0, told.cancellations(), "nothing was let go: ${told.written}")
    }

    @Test
    fun aClientReadCancelledByATimeoutLeavesTheBlockedTrailersForTheNext() =
        recordedTest {
            trailersAfter4Seconds {
                assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { it.body.read(Deadline.UntilClosed) { } } }
            }
        }

    @Test
    fun aClientReadCancelledByItsCallerLeavesTheBlockedTrailersForTheNext() =
        recordedTest {
            trailersAfter4Seconds { response ->
                coroutineScope {
                    val reading = launch { response.body.read(Deadline.UntilClosed) { } }
                    delay(1.seconds)
                    reading.cancelAndJoin()
                }
            }
        }

    // === a request, on a server ===

    private suspend fun TestScope.serve(
        peer: TimedPeer,
        encoder: TimedPeer,
        told: ScriptedPeer,
        onRequest: suspend Http3ServerExchange.() -> Responded,
    ) {
        val config = config()
        val sinks =
            ArrayDeque<QuicSendStream>(serverUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(11, told))
        val connection = FakeQuicConnection(sinks, open(peerStream(6, encoder, config.clock), peerStream(0, peer, config.clock)))
        val options =
            Http3Told(
                waits = ServerWaits.Default.withHead(5.seconds).withContent(20.seconds),
                http3 = H3ServerSettings.Default.withQpackCapacity(4096.bytes),
            )
        coroutineScope {
            val serving =
                launch {
                    Http3ServerConnection(this, QuicLink(connection, config), config, 4096.bytes, onRequest, options = options).serve()
                }
            while (serving.children.count() > 0 && peer.endedAt == null && testScheduler.currentTime < 600_000) delay(1.seconds)
            delay(60.seconds)
            serving.cancel()
        }
    }

    private suspend fun TestScope.serverReadsTrailersAfterAFirstRead(firstRead: suspend Http3ServerExchange.() -> Unit) {
        val told = ScriptedPeer(emptyList())
        var handled = false
        serve(
            peer(0.seconds to request, 0.seconds to blocked).also { it.finAtEnd = true },
            peer(0.seconds to tableOpens, 4.seconds to inserts),
            told,
        ) {
            firstRead()
            val end = request.body.read(Deadline.Within(10.seconds)) { }
            assertEquals<Any>(End.PeerFinished, end.fold({ error("content") }, { it }))
            assertIs<Trailers.Received>(request.trailers(), "the message was not cut")
            handled = true
            respond(h3Head(Status(200)))
        }
        assertTrue(handled, "the handler failed")
        assertEquals(0, told.cancellations(), "nothing was let go: ${told.written}")
    }

    @Test
    fun aServerReadCancelledByATimeoutLeavesTheBlockedTrailersForTheNext() =
        recordedTest {
            serverReadsTrailersAfterAFirstRead {
                assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { request.body.read(Deadline.UntilClosed) { } } }
            }
        }

    @Test
    fun aServerReadCancelledByItsCallerLeavesTheBlockedTrailersForTheNext() =
        recordedTest {
            serverReadsTrailersAfterAFirstRead {
                coroutineScope {
                    val reading = launch { request.body.read(Deadline.UntilClosed) { } }
                    delay(1.seconds)
                    reading.cancelAndJoin()
                }
            }
        }

    @Test
    fun aRequestWhoseReadWasCancelledAndThatIsAnsweredWithoutAnotherLetsTheSectionGoOnce() =
        recordedTest {
            val told = ScriptedPeer(emptyList())
            serve(
                peer(0.seconds to request, 0.seconds to blocked).also { it.finAtEnd = true },
                peer(0.seconds to tableOpens),
                told,
            ) {
                coroutineScope {
                    val reading = launch { request.body.read(Deadline.UntilClosed) { } }
                    delay(1.seconds)
                    reading.cancelAndJoin()
                }
                respond(h3Head(Status(200)))
            }
            assertEquals(1, told.cancellations(), "the encoder is told once that the section is let go: ${told.written}")
        }

    // === a head that waits for the encoder stream ===

    @Test
    fun aRequestCancelledWhileItsHeadWaitsForTheEncoderStreamLetsTheSectionGoOnce() =
        recordedTest {
            val config = config()
            val told = ScriptedPeer(emptyList())
            val sinks =
                ArrayDeque<QuicSendStream>(
                    clientUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(clientUniIds.last(), told),
                )
            val connection =
                FakeQuicConnection(
                    sinks,
                    incoming = open(H3Wire.control(3), peerStream(7, peer(0.seconds to tableOpens), config.clock)),
                    bidi = ArrayDeque(listOf(FakeStream(0, peer(0.seconds to blocked).also { it.finAtEnd = true }, config.clock))),
                )
            coroutineScope {
                val client = bootstrapClient(this, connection, config)
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(1.seconds) { client.request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/"))) }
                }
                delay(5.seconds)
                coroutineContext.job.cancelChildren()
            }
            assertEquals(1, told.cancellations(), "the encoder is told once that the section is let go: ${told.written}")
        }

    // === what is ignored in front of content that is there ===

    private fun TestScope.messageOver(peer: TimedPeer): H3MessageReader {
        val config = config()
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)
        return H3MessageReader(
            Http3StreamReader(h3StreamOf(FakeReceive(3, peer, clock = config.clock), pool, config), StreamFrames.Message),
            Duration.INFINITE,
            { throw AssertionError("no field section was sent") },
            BodyBound.Unbounded,
            Http3FrameContext.REQUEST_BODY,
            {},
            BufferFactory.managed(),
        )
    }

    private suspend fun H3MessageReader.byteWithin(wait: Deadline): Outcome<Int, Failure> = body.read(wait) { readByte().toInt() }

    /** An unknown frame of no content, an unknown frame of two bytes, and DATA of 'a'. */
    private val ignoredThenContent = listOf(0x21, 0, 0x21, 2, 0, 0, 0, 1, 0x61)

    @Test
    fun ignoredFramesInFrontOfContentThatIsThereAreNoPassedWaitForAReadThatIsOut() =
        recordedTest {
            val message = messageOver(peer(0.seconds to ignoredThenContent))
            val read = message.byteWithin(Deadline.Within(Duration.ZERO))
            assertEquals('a'.code, read.fold({ it }, { error("a wait that was out passed with the content in: $it") }))
        }

    @Test
    fun nothingMoreToTakeIsAPassedWaitForAReadThatIsOut() =
        recordedTest {
            val message = messageOver(peer(0.seconds to listOf(0x21, 0)))
            val read = message.byteWithin(Deadline.Within(Duration.ZERO))
            assertIs<DeadlinePassed>(read.fold({ error("content: $it") }, { it }) as Failure)
        }
}
