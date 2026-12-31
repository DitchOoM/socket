@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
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
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.serverRig
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.read
import com.ditchoom.io.testkit.wait.PeerScript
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A wait is one wait, from the call that asks to its answer: whatever arrives meanwhile that does not answer it (a part of a frame's head,
 * a frame to ignore, an interim head, a field section that waits for the encoder stream) leaves the time it ends as it was.
 */
class OneWaitTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun TestScope.config(): TransportConfig =
        TransportConfig.Default
            .leaked()
            .withClocks(testScheduler.virtualClocks())
            .withWorkers(StandardTestDispatcher(testScheduler))

    private fun TestScope.peer(vararg pieces: Pair<Duration, List<Int>>) = TimedPeer(testScheduler, pieces.toList())

    /** [bytes] one at a time, each [each] after the one before it. */
    private fun dripped(
        each: Duration,
        bytes: List<Int>,
    ) = bytes.map { each to listOf(it) }.toTypedArray()

    private fun TestScope.messageOver(
        peer: TimedPeer,
        readTimeout: Duration = Duration.INFINITE,
    ): H3MessageReader {
        val config = config()
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)
        return H3MessageReader(
            Http3StreamReader(h3StreamOf(FakeReceive(3, peer, clock = config.clock), pool, config), StreamFrames.Message),
            readTimeout,
            { throw AssertionError("no field section was sent") },
            BodyBound.Unbounded,
            Http3FrameContext.REQUEST_BODY,
            {},
            BufferFactory.managed(),
        )
    }

    private suspend fun H3MessageReader.byteWithin(wait: Deadline): Outcome<Int, Failure> = body.read(wait) { readByte().toInt() }

    private fun assertPassed(read: Outcome<Int, Failure>) {
        assertIs<DeadlinePassed>(read.fold({ error("content: $it") }, { it }) as Failure)
    }

    // === a message's content ===

    /** One DATA frame of one byte, its type and its length as long as a peer may write them. */
    private val longHeaded = listOf(0xC0, 0, 0, 0, 0, 0, 0, 0, 0xC0, 0, 0, 0, 0, 0, 0, 1, 0x61)

    @Test
    fun aFramesHeadThatComesInPiecesIsWaitedForOnce() =
        recordedTest {
            val message = messageOver(peer(*dripped(4.seconds, longHeaded)))
            assertPassed(message.byteWithin(Deadline.Within(5.seconds)))
            assertEquals(5_000, testScheduler.currentTime)
            // The wait passed for that read alone: the next one goes on where the frame is.
            assertEquals('a'.code, message.byteWithin(Deadline.UntilClosed).fold({ it }, { error("$it") }))
            assertEquals(4_000L * longHeaded.size, testScheduler.currentTime)
        }

    @Test
    fun aFramesHeadAndItsContentAreOneWait() =
        recordedTest {
            val message = messageOver(peer(4.seconds to listOf(0, 1), 4.seconds to listOf(0x61)))
            assertPassed(message.byteWithin(Deadline.Within(5.seconds)))
            assertEquals(5_000, testScheduler.currentTime)
            assertEquals('a'.code, message.byteWithin(Deadline.Within(5.seconds)).fold({ it }, { error("$it") }))
        }

    @Test
    fun whatIsIgnoredAHeadAndItsContentAreOneWait() =
        recordedTest {
            val message = messageOver(peer(1.seconds to listOf(0x21, 0), 3.seconds to listOf(0, 1), 3.seconds to listOf(0x61)))
            assertPassed(message.byteWithin(Deadline.Within(5.seconds)))
            assertEquals(5_000, testScheduler.currentTime)
        }

    @Test
    fun aReadsConfiguredWaitIsOneToo() =
        recordedTest {
            val message = messageOver(peer(*dripped(4.seconds, longHeaded)), readTimeout = 5.seconds)
            val passed = assertFailsWith<Http3TransportException> { message.byteWithin(Deadline.UntilClosed) }
            assertEquals(5.seconds, assertIs<Http3TransportFailure.NotNow.ReadDeadlinePassed>(passed.failure).deadline)
            assertEquals(5_000, testScheduler.currentTime)
        }

    /** Every piece of content begins a new wait: a slow upload that goes on is never cut. */
    @Test
    fun contentThatKeepsComingSlowlyIsReadToItsEnd() =
        recordedTest {
            val message = messageOver(peer(*Array(50) { 4.seconds to listOf(0, 1, 0x61) }), readTimeout = 5.seconds)
            repeat(50) { assertEquals('a'.code, message.byteWithin(Deadline.UntilClosed).fold({ it }, { error("$it") })) }
            assertEquals(200_000, testScheduler.currentTime)
        }

    /** The streams of a peer whose connection stays open. */
    private fun open(vararg streams: QuicIncomingStream) =
        flow {
            for (stream in streams) emit(stream)
            awaitCancellation()
        }

    // === a request, on a server ===

    private val get = listOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")
    private val request = H3Wire.headers(*get.toTypedArray())

    /** The same HEADERS frame, its type written as long as it may be. */
    private val longRequest = listOf(0xC0, 0, 0, 0, 0, 0, 0, 1) + request.drop(1)

    /** HEADERS whose one field is the first entry the peer's encoder will insert. */
    private val blocked = listOf(0x01, 0x03, 0x02, 0x00, 0x80)

    /** The encoder stream's type, a table of 4096 bytes, and the entry `x: y`. */
    private val tableOpens = listOf(Http3StreamType.QPACK_ENCODER.toInt(), 0x3f, 0xe1, 0x1f)
    private val inserts = listOf(0x41, 'x'.code, 0x01, 'y'.code)

    private suspend fun TestScope.serve(
        peer: TimedPeer,
        options: Http3ServerOptions,
        encoder: TimedPeer = peer(),
        toldEncoder: ScriptedPeer = ScriptedPeer(emptyList()),
        onRequest: suspend Http3ServerExchange.() -> Responded,
    ) {
        val config = config()
        val sinks =
            ArrayDeque<QuicSendStream>(serverUniIds.dropLast(1).map { FakeSend(it, ScriptedPeer(emptyList())) } + FakeSend(11, toldEncoder))
        val connection =
            FakeQuicConnection(sinks, open(peerStream(6, encoder, config.clock), peerStream(0, peer, config.clock)))
        coroutineScope {
            val serving =
                launch {
                    Http3ServerConnection(this, QuicLink(connection, config), config, 4096.bytes, onRequest, waits = options).serve()
                }
            // The encoder's stream stays open: the connection is over for the test once the request's handler is.
            while (serving.children.count() > 0 && peer.endedAt == null && testScheduler.currentTime < 600_000) delay(1.seconds)
            delay(60.seconds)
            serving.cancel()
        }
        val closed = if (connection.closeErrorCode.isCompleted) "closed with ${connection.closeErrorCode.await()}" else "open"
        assertEquals("open", closed, "one stream's wait is not the connection's end")
    }

    private val fiveSeconds =
        Http3ServerOptions.Default
            .withHeadWait(Deadline.Within(5.seconds))
            .withContentWait(Deadline.Within(5.seconds))
            .withQpackCapacity(4096.bytes)

    private fun TestScope.assertCancelledAtFiveSeconds(peer: TimedPeer) {
        assertEquals(Http3ErrorCode.REQUEST_CANCELLED, peer.endedWith)
        assertEquals(5_000, peer.endedAt)
    }

    @Test
    fun aRequestsHeadThatComesInPiecesIsWaitedForOnce() =
        recordedTest {
            val peer = peer(*dripped(4.seconds, longRequest))
            serve(peer, fiveSeconds) { throw AssertionError("a request ran before its head was whole") }
            assertCancelledAtFiveSeconds(peer)
        }

    @Test
    fun aStreamsTypeThatComesInPiecesIsWaitedForOnce() =
        recordedTest {
            val peer = peer(*dripped(4.seconds, listOf(0xC0, 0, 0, 0, 0, 0, 0, 0x21)))
            serve(peer(), fiveSeconds, encoder = peer) { throw AssertionError("no request was sent") }
            assertCancelledAtFiveSeconds(peer)
        }

    @Test
    fun theLookForAWebTransportStreamAndTheRequestsHeadAreOneWait() =
        recordedTest {
            val config = config()
            val rig = serverRig(config, onRequest = { throw AssertionError("a request ran before its head was whole") })
            // The first byte is a whole type; the frame's length never comes. The head's wait is 30 seconds.
            val peer = peer(20.seconds to listOf(0x01))
            rig.arrive(peerStream(0, peer, config.clock))
            delay(90.seconds)
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, peer.endedWith)
            assertEquals(30_000, peer.endedAt)
            rig.end()
        }

    @Test
    fun aWebTransportStreamsTypeAndItsSessionAreOneWait() =
        recordedTest {
            val config = config()
            val rig = serverRig(config)
            val type = varint(WebTransportWire.WT_UNI_STREAM_TYPE)
            // Its session id is of two bytes, and the second never comes.
            val peer = peer(20.seconds to type, 5.seconds to listOf(0x40))
            rig.arrive(peerStream(2, peer, config.clock))
            delay(90.seconds)
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, peer.endedWith)
            assertEquals(30_000, peer.endedAt)
            rig.end()
        }

    @Test
    fun aHeadThatNeedsTheEncoderStreamIsWaitedForNoLonger() =
        recordedTest {
            val told = ScriptedPeer(emptyList())
            val peer = peer(2.seconds to blocked)
            serve(peer, fiveSeconds, encoder = peer(0.seconds to tableOpens), toldEncoder = told) {
                throw AssertionError("a request ran without its head")
            }
            assertCancelledAtFiveSeconds(peer)
            assertEquals(
                listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x40),
                told.written,
                "the encoder is told, once, that stream 0 is let go",
            )
        }

    @Test
    fun trailersThatNeedTheEncoderStreamAreWaitedForAsLongAsTheReadAndThenReadByTheNext() =
        recordedTest {
            val peer = peer(0.seconds to request, 0.seconds to blocked)
            val told = ScriptedPeer(emptyList())
            var handled = false
            serve(
                peer,
                fiveSeconds,
                encoder = peer(0.seconds to tableOpens, 4.seconds to inserts),
                toldEncoder = told,
            ) {
                repeat(2) {
                    val passed = request.body.read(Deadline.Within(1.seconds)) { }
                    assertIs<DeadlinePassed>(passed.fold({ error("content") }, { it }) as Failure)
                    assertEquals(1_000L * (it + 1), testScheduler.currentTime)
                    assertEquals(Trailers.NotReached, request.trailers())
                }
                val end = request.body.read(Deadline.Within(3.seconds)) { }
                assertEquals<Any>(End.PeerFinished, end.fold({ error("content") }, { it }))
                assertEquals(4_000, testScheduler.currentTime)
                assertIs<Trailers.Received>(request.trailers())
                handled = true
                respond(h3Head(Status(200)))
            }
            assertTrue(handled, "the handler failed")
            assertEquals(
                listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x01, 0x80),
                told.written.take(3),
                "the entry is counted and the section acknowledged, and nothing was let go",
            )
        }

    @Test
    fun trailersNobodyWaitsForAnyLongerAreLetGoOnce() =
        recordedTest {
            val told = ScriptedPeer(emptyList())
            serve(
                peer(0.seconds to request, 0.seconds to blocked),
                fiveSeconds,
                encoder = peer(0.seconds to tableOpens),
                toldEncoder = told,
            ) {
                assertTrue(request.body.read(Deadline.Within(1.seconds)) { }.fold({ false }, { it is DeadlinePassed }))
                respond(h3Head(Status(200)))
            }
            assertEquals(listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x40), told.written)
        }

    // === an answer, on a client ===

    private suspend fun <T> TestScope.asking(
        peer: TimedPeer,
        encoder: TimedPeer = peer(),
        ask: suspend com.ditchoom.http.h3.client.Http3Connection.() -> T,
    ): T {
        val config = config().withReadPolicy(Deadline.Within(5.seconds))
        val connection =
            FakeQuicConnection(
                uniSinks(*clientUniIds),
                incoming = open(H3Wire.control(3), peerStream(7, encoder, config.clock)),
                bidi = ArrayDeque(listOf(FakeStream(0, peer, config.clock))),
            )
        return coroutineScope { bootstrapClient(this, connection, config).ask().also { coroutineContext.job.cancelChildren() } }
    }

    private suspend fun TestScope.assertTheAnswersHeadIsWaitedForFiveSeconds(
        peer: TimedPeer,
        encoder: TimedPeer = peer(),
    ) {
        val passed =
            asking(peer, encoder) {
                assertFailsWith<Http3TransportException> { request(Http3Request(Method.Get, Authority("h.test"), RequestTarget("/"))) }
            }
        assertEquals(5.seconds, assertIs<Http3TransportFailure.NotNow.ReadDeadlinePassed>(passed.failure).deadline)
        assertEquals(5_000, testScheduler.currentTime)
    }

    private val interim = H3Wire.headers(":status" to "103")

    @Test
    fun interimHeadsAndTheAnswersHeadAreOneWait() =
        recordedTest { assertTheAnswersHeadIsWaitedForFiveSeconds(peer(*Array(20) { 2.seconds to interim })) }

    @Test
    fun anAnswersHeadThatComesInPiecesIsWaitedForOnce() =
        recordedTest {
            assertTheAnswersHeadIsWaitedForFiveSeconds(
                peer(
                    *dripped(
                        4.seconds,
                        listOf(0xC0, 0, 0, 0, 0, 0, 0, 1) + interim.drop(1),
                    ),
                ),
            )
        }

    @Test
    fun anAnswersHeadThatNeedsTheEncoderStreamIsWaitedForNoLonger() =
        recordedTest { assertTheAnswersHeadIsWaitedForFiveSeconds(peer(2.seconds to blocked), encoder = peer(0.seconds to tableOpens)) }

    @Test
    fun interimHeadsAndAConnectsAnswerAreOneWait() =
        recordedTest {
            val peer = peer(*Array(20) { 4.seconds to interim })
            val passed =
                asking(peer) {
                    val stream = openRequestStream()
                    assertFailsWith<Http3TransportException> {
                        readConnectHead(stream, Http3StreamReader(stream, StreamFrames.Message), Deadline.Within(PROTOCOL_WAIT))
                    }
                }
            assertIs<Http3TransportFailure.NotNow.ReadDeadlinePassed>(passed.failure)
            assertEquals(PROTOCOL_WAIT.inWholeMilliseconds, testScheduler.currentTime)
        }
}

/** What the peer of this script sends, each piece with the gap after the one before it (the first after the start): as [TimedPeer] takes them. */
internal fun PeerScript.gaps(): List<Pair<Duration, List<Int>>> {
    var last = Duration.ZERO
    return pieces.map { piece -> (piece.at - last).also { last = piece.at } to piece.bytes }
}

/**
 * A peer whose bytes arrive at set moments of a test's virtual time, whether or not anybody reads: each of [pieces] its time after the one
 * before it. Then it is silent, its stream open.
 */
internal class TimedPeer(
    private val scheduler: TestCoroutineScheduler,
    private val pieces: List<Pair<Duration, List<Int>>>,
    /** Called when this side ended the stream. */
    private val whenEnded: () -> Unit = {},
) : OwnedStream,
    PeerSees {
    private var next = 0
    private var last = scheduler.currentTime

    /** The peer finishes its stream once all [pieces] were read. */
    var finAtEnd = false

    /** The peer resets its stream with this code at this time of the test, once all [pieces] were read. */
    var resetAtEnd: Pair<Long, Duration>? = null

    /** The code this side ended the stream with, or that it did not. */
    var endedWith: Long? = null
        private set

    /** The test's time, in milliseconds, at which it did. */
    var endedAt: Long? = null
        private set

    override val isOpen: Boolean get() = true
    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = Deadline.UntilClosed

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> {
        if (next == pieces.size && finAtEnd) return Outcome.failed(End.PeerFinished)
        resetAtEnd?.let { (code, at) ->
            if (next == pieces.size) {
                val wait = (at.inWholeMilliseconds - scheduler.currentTime).milliseconds
                if (wait > deadline) withTimeout(deadline) { awaitCancellation() }
                delay(wait)
                throw PeerStreamReset(code)
            }
        }
        if (next == pieces.size) withTimeout(deadline) { awaitCancellation() }
        val (after, bytes) = pieces[next]
        val due = last + after.inWholeMilliseconds
        val wait = (due - scheduler.currentTime).milliseconds
        if (wait > deadline) withTimeout(deadline) { awaitCancellation() }
        delay(wait)
        next++
        last = due
        return H3Wire.chunk(bytes)
    }

    override suspend fun close() = Unit

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = throw UnsupportedOperationException("the fake core writes through PeerSees")

    override fun reset(code: Long) {
        if (endedWith != null) return
        endedWith = code
        endedAt = scheduler.currentTime
        whenEnded()
    }

    override fun stopped(code: Long) = reset(code)
}
