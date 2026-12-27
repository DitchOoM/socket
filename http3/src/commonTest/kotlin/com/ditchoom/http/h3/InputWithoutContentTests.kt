@file:OptIn(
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
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.webtransport.ConnectRead
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportViolation
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestResult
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
 * Input that is not for the application: frames and capsules a reader ignores, empty DATA, interim heads, instructions that change nothing.
 * Reading it leaves the others their turn, a cancel its effect and a wait its end, and is bounded for a stream and for a connection. What
 * padding and greasing send of it changes nothing.
 */
class InputWithoutContentTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val clock = HeldClock()
    private val config = TransportConfig.Default.leaked().withClocks(Clocks(clock, TestCoroutineScheduler().virtualClocks().wall))
    private val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)

    /**
     * Its next bytes are always there: [first], then [again], for ever or in [pieces] pieces with [last] after them, the clock [each] further
     * at every piece. A test reads at most [enough] of them.
     */
    private inner class Repeating(
        first: List<Int>,
        again: List<Int>,
        private val each: Duration = Duration.ZERO,
        private var pieces: Int = Int.MAX_VALUE,
        private val last: List<Int> = emptyList(),
        private val enough: Int = ENOUGH,
    ) : OwnedStream,
        PeerSees {
        private var start = first
        private val piece = if (each > Duration.ZERO) again else List(maxOf(1, PIECE / again.size)) { again }.flatten()
        var given = 0
            private set
        var endedWith: Long? = null
            private set
        override val isOpen: Boolean get() = true
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val writePolicy: Deadline = Deadline.UntilClosed

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer> {
            if (given > enough) throw AssertionError("$given bytes were read, and the reader neither stopped nor let anybody else run")
            // As the core answers a read whose wait is over: at once, with its wait passed, when the next piece is later than that.
            if (each > deadline) withTimeout(deadline) { awaitCancellation() }
            clock.advance(each)
            val bytes =
                start.ifEmpty {
                    when (pieces) {
                        0 -> last
                        else -> piece.also { pieces-- }
                    }
                }
            start = emptyList()
            given += bytes.size
            return H3Wire.chunk(bytes)
        }

        override suspend fun close() = Unit

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("the fake core writes through PeerSees")

        override fun reset(code: Long) {
            if (endedWith == null) endedWith = code
        }

        override fun stopped(code: Long) = reset(code)
    }

    private fun streamOver(peer: OwnedStream) = h3StreamOf(FakeReceive(3, peer, clock = clock), pool, config)

    private fun messageOver(
        peer: OwnedStream,
        readTimeout: Duration = Duration.INFINITE,
    ) = H3MessageReader(
        Http3StreamReader(streamOver(peer), StreamFrames.Message),
        readTimeout,
        { throw AssertionError("no field section was sent") },
        BodyBound.Unbounded,
        Http3FrameContext.REQUEST_BODY,
        {},
        BufferFactory.managed(),
    )

    private fun connectOver(peer: OwnedStream) = ConnectStreamReader(FakeReceive(0, peer, clock = clock), pool, clock)

    /** [read] is under way when it is cancelled: the canceller has its turn within [TURN] bytes of input, and the read ends there. */
    private fun aCancelEnds(
        peer: Repeating,
        read: suspend CoroutineScope.() -> Unit,
    ): TestResult =
        recordedTest {
            val reading = launch { read() }
            launch { reading.cancel() }
            reading.join()
            assertTrue(reading.isCancelled, "the read ended by itself")
            assertTrue(peer.given <= TURN + 2 * PIECE, "cancelled after ${peer.given} bytes")
        }

    private fun aCancelEndsABodyRead(again: List<Int>) =
        Repeating(emptyList(), again).let { peer -> aCancelEnds(peer) { messageOver(peer).body.read { } } }

    private fun aCancelEndsASession(again: List<Int>) =
        Repeating(emptyList(), again).let { peer ->
            aCancelEnds(peer) { connectOver(peer).run { while (next() !is ConnectRead.Over) Unit } }
        }

    // === a message's content ===

    @Test
    fun aCancelEndsABodyReadUnderUnknownFrames() = aCancelEndsABodyRead(GREASE)

    @Test
    fun aCancelEndsABodyReadUnderEmptyData() = aCancelEndsABodyRead(EMPTY_DATA)

    @Test
    fun aBodyReadsWaitGoesOnUnderIgnoredInput(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, EMPTY_DATA)) {
                val peer = Repeating(emptyList(), again, each = 1.seconds)
                val passed = assertFailsWith<Http3TransportException> { messageOver(peer, readTimeout = 10.seconds).body.read { } }
                assertIs<Http3TransportFailure.NotNow.ReadDeadlinePassed>(passed.failure)
                assertEquals(10 * again.size, peer.given)
            }
        }

    @Test
    fun aReadsOwnDeadlineIsKept(): TestResult =
        recordedTest {
            val peer = Repeating(emptyList(), GREASE, each = 1.seconds)
            // Between two pieces, not on one: a piece is there or it is not.
            val got = messageOver(peer, readTimeout = 60.seconds).body.read(Deadline.Within(5500.milliseconds)) { }
            assertIs<DeadlinePassed>(got.fold({ error("content") }, { it }) as Failure)
            assertEquals(5 * GREASE.size, peer.given)
        }

    @Test
    fun aReadsOwnDeadlineIsKeptUnderSilenceToo(): TestResult =
        recordedTest {
            val got = messageOver(StalledStream(emptyList()), readTimeout = 60.seconds).body.read(Deadline.Within(5.seconds)) { }
            assertIs<DeadlinePassed>(got.fold({ error("content") }, { it }) as Failure)
            assertEquals(5_000, testScheduler.currentTime)
        }

    @Test
    fun ignoredInputBeforeContentIsBounded(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, EMPTY_DATA)) {
                val refused = assertFailsWith<Http3StreamException> { messageOver(Repeating(emptyList(), again)).body.read { } }
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, refused.errorCode)
            }
        }

    @Test
    fun aBodyWithSomeUnknownFramesReadsAsItIs(): TestResult =
        recordedTest {
            // Near the bound between every two pieces, three times over it in all.
            val some = List(SOME / LARGE_GREASE.size) { LARGE_GREASE }.flatten()
            val peer = ScriptedPeer(List(4) { listOf(some, H3Wire.data("a")) }.flatten())
            val body = messageOver(peer).body
            repeat(4) { assertEquals('a'.code, body.read { readByte().toInt() }.fold({ it }, { error("$it") })) }
        }

    /** The head of an unknown frame of 5 MiB, its payload in 16 KiB pieces, and content after it. */
    private fun largeUnknownFrame(each: Duration) =
        Repeating(
            varint(0x21) + varint(LARGE.toLong()),
            List(LARGE_PIECE) { 0x47 },
            each,
            pieces = LARGE / LARGE_PIECE,
            last = H3Wire.data("a"),
            enough = 2 * LARGE,
        )

    @Test
    fun aLargeUnknownFrameIsPassedOverAsItArrivesAndNoneOfItIsHeld(): TestResult =
        recordedTest {
            // 80 KiB a second.
            val peer = largeUnknownFrame(each = 200.milliseconds)
            val receive = FakeReceive(3, peer, clock = clock)
            val reader = Http3StreamReader(h3StreamOf(receive, pool, config), StreamFrames.Content)
            assertEquals('a'.code, assertIs<Http3Frame.Data>(reader.nextFrame()).payload.readByte().toInt())
            assertTrue(receive.mostHeld <= LARGE_PIECE + 16, "the stream held ${receive.mostHeld} bytes of it at once")
        }

    @Test
    fun aLargeUnknownFrameIsBoundedAsManySmallOnesAre(): TestResult =
        recordedTest {
            val peer = largeUnknownFrame(each = 1.milliseconds)
            val refused = assertFailsWith<Http3StreamException> { messageOver(peer).body.read { } }
            assertIs<Http3Violation.Abuse.NothingButIgnored>(refused.violation)
            assertTrue(peer.given in IgnoredInput.MOST - 2 * LARGE_PIECE..IgnoredInput.MOST + LARGE_PIECE, "after ${peer.given} bytes")
        }

    /** A wait ends inside an unknown frame as it does between frames, and the next read goes on inside it. */
    @Test
    fun aReadsDeadlinePassesInsideALargeUnknownFrame(): TestResult =
        recordedTest {
            val message = messageOver(largeUnknownFrame(each = 200.milliseconds))
            val got = message.body.read(Deadline.Within(5.seconds)) { }
            assertIs<DeadlinePassed>(got.fold({ error("content") }, { it }) as Failure)
            assertEquals('a'.code, message.body.read { readByte().toInt() }.fold({ it }, { error("$it") }))
        }

    @Test
    fun aStreamFinishedInsideAnUnknownFrameIsCutShort(): TestResult =
        recordedTest {
            val message = messageOver(ScriptedPeer(listOf(varint(0x21) + varint(10) + listOf(1, 2, 3))))
            val cut = assertFailsWith<Http3StreamException> { message.body.read { } }
            assertEquals(5, assertIs<Http3Violation.Frame.FrameTruncatedAtEnd>(cut.violation).trailingBytes.toIntClamped())
        }

    /** What came before a head and what comes after it are each bounded on their own. */
    @Test
    fun aHeadIsSomethingBetweenIgnoredInput(): TestResult =
        recordedTest {
            val some = List(SOME / LARGE_GREASE.size) { LARGE_GREASE }.flatten()
            val reader = Http3StreamReader(streamOver(ScriptedPeer(listOf(some, request, some, H3Wire.data("a")))), StreamFrames.Message)
            assertIs<Http3Frame.Headers>(reader.nextFrame())
            assertIs<Http3Frame.Data>(reader.reading(StreamFrames.Content).nextFrame())
        }

    /** Unknown frames before, between and after everything a request has, as a peer that greases sends them. */
    @Test
    fun aGreasedRequestIsServed(): TestResult =
        recordedTest {
            val grease = GREASE + listOf(0x40, 0x40, 0x03, 1, 2, 3) + varint(0x1f * 1_000_000L + 0x21) + listOf(1, 7)
            val control = listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(Http3Frame.Settings(emptyList())) + grease
            val peer = ScriptedPeer(listOf(grease + request + grease + H3Wire.data("a") + grease + H3Wire.data("b") + grease))
            var body = ""
            val connection =
                serve(listOf(peerStream(2, OpenCriticalStream(control)), peerStream(0, peer))) {
                    while (true) body += request.body.read { readString() }.fold({ it }, { break })
                    respond(h3Head(Status(200)))
                }
            assertEquals("ab", body)
            assertEquals(null, peer.endedWith)
            assertTrue(!connection.closeErrorCode.isCompleted)
        }

    /** 5 MiB in DATA frames of 100 bytes with a small unknown frame after each: content is between them all. */
    @Test
    fun aLongUploadInSmallFramesIsReadToItsEnd(): TestResult =
        recordedTest {
            val hundred = H3Wire.data("x".repeat(100)) + GREASE
            val peer =
                Repeating(
                    emptyList(),
                    List(100) { hundred }.flatten(),
                    1.milliseconds,
                    pieces = 520,
                    last = H3Wire.data("!"),
                    enough =
                        2 * LARGE,
                )
            val body = messageOver(peer).body
            var read = 0
            while (true) {
                val last =
                    body
                        .read {
                            read += remaining
                            readString().last()
                        }.fold({ it }, { error("$it") })
                if (last == '!') break
            }
            assertEquals(520 * 100 * 100 + 1, read)
        }

    // === a WebTransport session's CONNECT stream ===

    @Test
    fun aCancelEndsASessionsReaderUnderUnknownFrames() = aCancelEndsASession(GREASE)

    @Test
    fun aCancelEndsASessionsReaderUnderEmptyData() = aCancelEndsASession(EMPTY_DATA)

    @Test
    fun aCancelEndsASessionsReaderUnderUnknownCapsules() = aCancelEndsASession(dataFrame(capsule(0x21, emptyList())))

    @Test
    fun aCancelEndsASessionsReaderUnderDrainCapsules() = aCancelEndsASession(dataFrame(drainCapsule))

    @Test
    fun ignoredInputOfASessionIsBounded(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, EMPTY_DATA, dataFrame(capsule(0x21, emptyList())), dataFrame(drainCapsule))) {
                val reader = connectOver(Repeating(emptyList(), again))
                var read = reader.next()
                while (read !is ConnectRead.Over) read = reader.next()
                val broke = assertIs<WebTransportViolation.Framing>(assertIs<WebTransportSessionEnd.PeerViolated>(read.end).violation)
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, broke.violation.errorCode)
                reader.release()
            }
        }

    @Test
    fun ignoredInputThatComesSlowlyLeavesASessionAsItIs(): TestResult =
        recordedTest {
            // Many times the bound, a bound's worth in more than its time.
            val slowly = Repeating(emptyList(), List(1024) { GREASE }.flatten(), each = 1.seconds)
            val reading = launch { connectOver(slowly).next() }
            launch {
                while (slowly.given < SLOWLY) kotlinx.coroutines.yield()
                reading.cancel()
            }
            reading.join()
            assertTrue(reading.isCancelled, "the session ended after ${slowly.given} bytes")
        }

    // === the connection's own streams, and requests, on a server ===

    private val clientControl = listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(Http3Frame.Settings(emptyList()))
    private val request =
        H3Wire.headers(
            listOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/").map { (n, v) ->
                QpackHeaderField(n, v)
            },
        )

    private fun setCapacityZero() = listOf(0x20)

    private fun cancelStream() = listOf(0x44)

    private suspend fun CoroutineScope.serve(
        streams: List<QuicIncomingStream>,
        options: Http3ServerOptions = Http3ServerOptions.Default,
        onRequest: suspend Http3ServerExchange.() -> Responded = { respond(h3Head(Status(200))) },
    ): FakeQuicConnection {
        val connection = FakeQuicConnection(uniSinks(*serverUniIds), streams)
        Http3ServerConnection(this, QuicLink(connection, config), config, 0.bytes, onRequest, waits = options).serve()
        return connection
    }

    @Test
    fun ignoredCapsulesWithPayloadAreBounded(): TestResult =
        recordedTest {
            val reader = connectOver(Repeating(emptyList(), dataFrame(capsule(0x21, List(1000) { 0x47 }))))
            var read = reader.next()
            while (read !is ConnectRead.Over) read = reader.next()
            val broke = assertIs<WebTransportViolation.Framing>(assertIs<WebTransportSessionEnd.PeerViolated>(read.end).violation)
            assertIs<Http3Violation.Abuse.NothingButIgnored>(broke.violation)
            reader.release()
        }

    /** A session may live on the capsules this side knows and does not use: the others keep their turn, and the session goes on. */
    private fun aSessionGoesOnUnder(known: List<Int>): TestResult =
        recordedTest {
            val capsule = dataFrame(known)
            // Twice what would have given the session up, had a capsule it knows been counted as one it ignores: the bytes of that many frames.
            val beyondTheBound = 2L * IgnoredInput.MOST * capsule.size / (IgnoredInput.UNIT + capsule.size)
            val peer = Repeating(emptyList(), capsule, enough = 2 * LARGE)
            val reading = launch { connectOver(peer).next() }
            launch {
                while (peer.given < beyondTheBound && !reading.isCompleted) kotlinx.coroutines.yield()
                reading.cancel()
            }
            reading.join()
            assertTrue(reading.isCancelled, "the session ended after ${peer.given} bytes")
        }

    @Test
    fun aSessionGoesOnUnderDatagramCapsules() = aSessionGoesOnUnder(capsule(WebTransportWire.DATAGRAM_CAPSULE, List(1000) { 0x47 }))

    @Test
    fun aSessionGoesOnUnderFlowControlCapsules() = aSessionGoesOnUnder(capsule(WebTransportWire.WT_MAX_DATA, varint(1_000_000)))

    /** A request that comes after [peer]'s stream is answered while the connection reads it, and a cancel ends the connection's reading. */
    private fun othersHaveATurnBeside(
        id: Long,
        peer: Repeating,
    ): TestResult =
        recordedTest {
            var givenAtRequest = -1
            val serving =
                launch {
                    serve(listOf(peerStream(id, peer, clock), peerStream(400, ScriptedPeer(listOf(request))))) {
                        givenAtRequest = peer.given
                        respond(h3Head(Status(200)))
                    }
                }
            launch {
                while (givenAtRequest < 0) kotlinx.coroutines.yield()
                serving.cancel()
            }
            serving.join()
            assertTrue(givenAtRequest in 0..TURN + 2 * PIECE, "the request ran after $givenAtRequest bytes")
        }

    @Test
    fun othersHaveATurnBesideAControlStreamOfUnknownFrames() = othersHaveATurnBeside(2, Repeating(clientControl, GREASE))

    @Test
    fun othersHaveATurnBesideAControlStreamThatRepeatsItself() =
        othersHaveATurnBeside(2, Repeating(clientControl, H3Wire.frame(Http3Frame.MaxPushId(1))))

    @Test
    fun othersHaveATurnBesideAnEncoderStream() =
        othersHaveATurnBeside(6, Repeating(listOf(Http3StreamType.QPACK_ENCODER.toInt()), setCapacityZero()))

    @Test
    fun othersHaveATurnBesideADecoderStream() =
        othersHaveATurnBeside(6, Repeating(listOf(Http3StreamType.QPACK_DECODER.toInt()), cancelStream()))

    @Test
    fun othersHaveATurnBesideAStreamOfAnUnknownType() = othersHaveATurnBeside(6, Repeating(listOf(0x21), listOf(0x55)))

    @Test
    fun othersHaveATurnBesideARequestWithoutAHead() = othersHaveATurnBeside(0, Repeating(emptyList(), GREASE))

    @Test
    fun othersHaveATurnBesideContentNobodyReads() = othersHaveATurnBeside(0, Repeating(request, H3Wire.data("x")))

    /** What a server ends the stream [id] of [peer] with, or the whole connection. */
    private suspend fun CoroutineScope.endOf(
        id: Long,
        peer: Repeating,
        options: Http3ServerOptions = Http3ServerOptions.Default,
    ): Long? {
        val connection = FakeQuicConnection(uniSinks(*serverUniIds), listOf(peerStream(id, peer, clock)))
        val serving =
            launch {
                Http3ServerConnection(
                    this,
                    QuicLink(connection, config),
                    config,
                    0.bytes,
                    { respond(h3Head(Status(200))) },
                    waits = options,
                ).serve()
            }
        while (serving.isActive && peer.endedWith == null && !connection.closeErrorCode.isCompleted) kotlinx.coroutines.yield()
        serving.cancel()
        serving.join()
        return if (connection.closeErrorCode.isCompleted) connection.closeErrorCode.await() else peer.endedWith
    }

    @Test
    fun ignoredInputIsBoundedOnEachStreamOfAServer(): TestResult =
        recordedTest {
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, endOf(2, Repeating(clientControl, GREASE)), "the control stream")
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, endOf(0, Repeating(emptyList(), GREASE)), "a request before its head")
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, endOf(6, Repeating(listOf(0x21), listOf(0x55))), "an unknown stream")
        }

    @Test
    fun aRequestsHeadIsWaitedForNoLongerThanTheHeadWait(): TestResult =
        recordedTest {
            val peer = Repeating(emptyList(), GREASE, each = 1.seconds)
            val impatient = Http3ServerOptions.Default.withHeadWait(Deadline.Within(5.seconds))
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, endOf(0, peer, impatient))
            assertEquals(5 * GREASE.size, peer.given)
        }

    @Test
    fun contentNobodyReadsIsTakenNoLongerThanTheContentWait(): TestResult =
        recordedTest {
            val content = H3Wire.data("x")
            val peer = Repeating(request, content, each = 1.seconds)
            serve(listOf(peerStream(0, peer, clock)), Http3ServerOptions.Default.withContentWait(Deadline.Within(5.seconds)))
            assertEquals(request.size + 5 * content.size, peer.given)
        }

    /** Slow input is counted from its start again, and so is what comes after content. */
    @Test
    fun ignoredInputIsBoundedWithinATime() {
        val ignored = IgnoredInput(clock)
        ignored.ignore(IgnoredInput.MOST)
        clock.advance(20.seconds)
        assertTrue(ignored.next() != BeforeReading.GiveUp)
        ignored.ignore(IgnoredInput.MOST)
        assertEquals(BeforeReading.GiveUp, ignored.next())
        ignored.progress()
        assertTrue(ignored.next() != BeforeReading.GiveUp)
    }

    /** A busy client's requests each have their priority changed: none of that is ignored, however much comes. */
    @Test
    fun aControlStreamOfNewPrioritiesIsReadOn(): TestResult =
        recordedTest {
            val update = listOf(0x80, 0x0f, 0x07, 0x00) + varint(4) + varint(0) + listOf('u'.code, '='.code, '1'.code)
            val peer = Repeating(clientControl, update)
            val connection = FakeQuicConnection(uniSinks(*serverUniIds), listOf(peerStream(2, peer)))
            val serving =
                launch {
                    Http3ServerConnection(this, QuicLink(connection, config), config, 0.bytes, { respond(h3Head(Status(200))) }).serve()
                }
            while (peer.given < SLOWLY) kotlinx.coroutines.yield()
            serving.cancel()
            assertTrue(!connection.closeErrorCode.isCompleted, "the connection ended")
        }

    /** The observer hears why a stream was left: the peer broke no rule of messages. */
    @Test
    fun theObserverHearsThatAStreamWasLeftUnread(): TestResult =
        recordedTest {
            for ((id, peer) in listOf(0L to Repeating(emptyList(), GREASE), 6L to Repeating(listOf(0x21), listOf(0x55)))) {
                val told = ToldFacts()
                val watched = told.config.withClocks(config.clocks)
                val connection = FakeQuicConnection(uniSinks(*serverUniIds), listOf(peerStream(id, peer, clock)))
                val serving =
                    launch {
                        Http3ServerConnection(
                            this,
                            QuicLink(connection, watched),
                            watched,
                            0.bytes,
                            { respond(h3Head(Status(200))) },
                        ).serve()
                    }
                val why =
                    when (val fact = told.first { it is StreamResetByUs || it is StreamStoppedByUs }) {
                        is StreamResetByUs -> fact.why
                        else -> (fact as StreamStoppedByUs).why
                    }
                assertEquals<ResetWhy>(ResetWhy.LeftUnread, why)
                serving.cancel()
            }
        }

    // === a connection ===

    private val onceTooMany = StreamsGivenUp.AT_ONCE + 1

    /** What a server closes the connection of [streams] with, or null when it goes on. */
    private suspend fun CoroutineScope.serverClosesWith(streams: List<QuicIncomingStream>): Long? =
        serve(streams).closeErrorCode.let { if (it.isCompleted) it.await() else null }

    private fun manyOnAServer(
        count: Int,
        stream: (Int) -> QuicIncomingStream,
    ) = List(count, stream)

    @Test
    fun aServersConnectionEndsOnceTooManyRequestsWereIgnoredInput(): TestResult =
        recordedTest {
            fun requests(count: Int) = manyOnAServer(count) { peerStream(4L * it, bulk(unknownFrameOfAnyLength), clock) }
            assertEquals(null, serverClosesWith(requests(StreamsGivenUp.AT_ONCE)))
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, serverClosesWith(requests(onceTooMany)))
        }

    @Test
    fun aServersConnectionEndsOnceTooManyUnknownStreamsWentOn(): TestResult =
        recordedTest {
            fun streams(count: Int) = manyOnAServer(count) { peerStream(4L * it + 2, bulk(listOf(0x21)), clock) }
            assertEquals(null, serverClosesWith(streams(StreamsGivenUp.AT_ONCE)))
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, serverClosesWith(streams(onceTooMany)))
        }

    /** Any number of short unknown streams, as a peer that greases opens them, are read to their ends. */
    @Test
    fun shortUnknownStreamsAreNotCounted(): TestResult =
        recordedTest {
            assertEquals(
                null,
                serverClosesWith(manyOnAServer(1000) { peerStream(4L * it + 2, ScriptedPeer(listOf(listOf(0x21, 1, 2))), clock) }),
            )
        }

    @Test
    fun aClientsConnectionEndsOnceTooManyAnswersWereIgnoredInput(): TestResult =
        recordedTest {
            val connection =
                FakeQuicConnection(
                    uniSinks(*clientUniIds),
                    incoming = listOf(H3Wire.control(3)),
                    bidi = ArrayDeque(List(onceTooMany) { FakeStream(4L * it, bulk(unknownFrameOfAnyLength), clock) }),
                )
            kotlinx.coroutines.coroutineScope {
                val client = bootstrapClient(this, connection, config)
                repeat(onceTooMany) {
                    assertTrue(!connection.closeErrorCode.isCompleted, "closed after $it")
                    assertFailsWith<Http3StreamException> { client.request(GET) }
                }
                coroutineContext.cancelChildren()
            }
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, connection.closeErrorCode.await())
        }

    /**
     * What a peer sends that is given up at once and costs the test nothing: [first], then for ever one shared, never copied piece of
     * [BULK] bytes. A frame head that promises more than a stream may ignore, or the type of a stream that is read to its end, is [first]; each
     * stream is given up after [IgnoredInput.MOST] bytes of the piece, in a handful of reads and not one frame decoded after the head. What
     * this test counts is the streams given up: the bound of one stream's bytes is [ignoredInputIsBoundedOnEachStreamOfAServer]'s.
     */
    private fun bulk(first: List<Int>) = BulkPeer(first, filler)

    private val filler =
        BufferFactory.managed().allocate(BULK.bytes).also {
            it.position(BULK)
            it.resetForRead()
        }

    /** A frame of an unknown type whose payload is more than a stream may ignore. */
    private val unknownFrameOfAnyLength = varint(0x21) + varint(MORE_THAN_IGNORED.toLong())

    private class BulkPeer(
        private var first: List<Int>,
        private val filler: ReadBuffer,
    ) : OwnedStream,
        PeerSees {
        override val isOpen: Boolean get() = true
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val writePolicy: Deadline = Deadline.UntilClosed

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer> {
            if (first.isNotEmpty()) return H3Wire.chunk(first).also { first = emptyList() }
            return Outcome.ok(filler.slice())
        }

        override suspend fun close() = Unit

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("the fake core writes through PeerSees")
    }

    // === an answer, and the connection's own stream, on a client ===

    /** What a client closes the connection of a server whose control stream is [control] with. */
    private suspend fun closedByClient(control: Repeating): Long {
        val connection = FakeQuicConnection(uniSinks(*clientUniIds), incoming = listOf(peerStream(3, control, clock)))
        return kotlinx.coroutines.coroutineScope {
            bootstrapClient(this, connection, config)
            while (!connection.closeErrorCode.isCompleted) kotlinx.coroutines.yield()
            coroutineContext.cancelChildren()
            connection.closeErrorCode.await()
        }
    }

    @Test
    fun ignoredInputIsBoundedOnAServersControlStream(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, H3Wire.frame(Http3Frame.GoAway(0)))) {
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, closedByClient(Repeating(clientControl, again)))
            }
        }

    private fun aCancelEndsAClientsConnection(again: List<Int>) =
        Repeating(clientControl, again).let { control ->
            aCancelEnds(control) {
                bootstrapClient(
                    this,
                    FakeQuicConnection(uniSinks(*clientUniIds), incoming = listOf(peerStream(3, control, clock))),
                    config,
                )
                kotlinx.coroutines.awaitCancellation()
            }
        }

    @Test
    fun aCancelEndsAClientsConnectionUnderUnknownFrames() = aCancelEndsAClientsConnection(GREASE)

    @Test
    fun aCancelEndsAClientsConnectionUnderGoAways() = aCancelEndsAClientsConnection(H3Wire.frame(Http3Frame.GoAway(0)))

    private suspend fun CoroutineScope.connect(peer: Repeating) {
        val connection =
            FakeQuicConnection(
                uniSinks(*clientUniIds),
                incoming = listOf(H3Wire.control(3)),
                bidi = ArrayDeque(listOf(FakeStream(0, peer, clock))),
            )
        val client = bootstrapClient(this, connection, config)
        val stream = client.openRequestStream()
        client.readConnectHead(stream, Http3StreamReader(stream, StreamFrames.Message), Deadline.Within(PROTOCOL_WAIT))
    }

    @Test
    fun aCancelEndsTheWaitForAConnectsAnswerUnderUnknownFrames() =
        Repeating(emptyList(), GREASE).let { peer -> aCancelEnds(peer) { connect(peer) } }

    @Test
    fun aCancelEndsTheWaitForAConnectsAnswerUnderInterimHeads() =
        Repeating(emptyList(), INTERIM).let { peer -> aCancelEnds(peer) { connect(peer) } }

    @Test
    fun ignoredInputBeforeAConnectsAnswerIsBounded(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, INTERIM)) {
                val refused =
                    assertFailsWith<Http3StreamException> { kotlinx.coroutines.coroutineScope { connect(Repeating(emptyList(), again)) } }
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, refused.errorCode)
            }
        }

    private suspend fun CoroutineScope.ask(peer: Repeating) {
        val connection =
            FakeQuicConnection(
                uniSinks(*clientUniIds),
                incoming = listOf(H3Wire.control(3)),
                bidi = ArrayDeque(listOf(FakeStream(0, peer, clock))),
            )
        bootstrapClient(this, connection, config)
            .request(GET)
    }

    @Test
    fun aCancelEndsTheWaitForAnAnswerUnderUnknownFrames() = Repeating(emptyList(), GREASE).let { peer -> aCancelEnds(peer) { ask(peer) } }

    @Test
    fun aCancelEndsTheWaitForAnAnswerUnderInterimHeads() = Repeating(emptyList(), INTERIM).let { peer -> aCancelEnds(peer) { ask(peer) } }

    @Test
    fun ignoredInputBeforeAnAnswerIsBounded(): TestResult =
        recordedTest {
            for (again in listOf(GREASE, INTERIM)) {
                val peer = Repeating(emptyList(), again)
                // The connection's own reads end with the asking.
                val refused =
                    assertFailsWith<Http3StreamException> {
                        kotlinx.coroutines.coroutineScope { ask(peer) }
                    }
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, refused.errorCode)
                assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, peer.endedWith)
            }
        }

    private companion object {
        /** About what one packet brings. */
        const val PIECE = 1200

        /** The most input a reader takes before the others have a turn. */
        const val TURN = 64 * 1024

        /** More than any of these readers takes. */
        const val ENOUGH = 2 * 1024 * 1024
        const val SOME = 900 * 1024
        const val SLOWLY = 1024 * 1024

        const val LARGE = 5 * 1024 * 1024
        const val LARGE_PIECE = 16 * 1024
        const val BULK = 256 * 1024

        /** More than [IgnoredInput.MOST], by a lot. */
        const val MORE_THAN_IGNORED = 16 * 1024 * 1024

        val GET = Http3Request(Method.Get, Authority("h.test"), RequestTarget("/"))
        val GREASE = listOf(0x21, 0x00)
        val LARGE_GREASE = varint(0x21) + varint(1000) + List(1000) { 0x47 }
        val EMPTY_DATA = listOf(0x00, 0x00)
        val INTERIM = H3Wire.headers(listOf(QpackHeaderField(":status", "103")))
    }
}
