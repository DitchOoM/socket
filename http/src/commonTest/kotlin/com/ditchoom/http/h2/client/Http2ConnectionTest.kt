@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.Trailers
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.client.HttpBusy
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP/2 client connection of `:http`, against a scripted server on a virtual link: one test per rule, each in a forced order and
 * on virtual time, so a wait that took time would show as time spent.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)
class Http2ConnectionTest {
    private class Rig(
        val net: VirtualTransport,
        val owner: ConnectionScope,
        val link: MachineHarness,
        val peer: Http2Peer,
        val connection: Http2Connection,
    )

    private val example = Origin.Https("example.test")

    private fun <T> Outcome<T>.value(): T = fold({ it }, { fail("expected Ok, was $it") })

    private fun <T> Outcome<T>.failure(): Failure = fold({ fail("expected a failure, was $it") }, { it })

    private suspend fun TestScope.connected(
        options: Http2Options = Http2Options.Default,
        vararg hello: Pair<Int, Long>,
        memory: BufferFactory = BufferFactory.managed(),
        owner: ConnectionScope = ownerOnTheTest(),
    ): Rig {
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, HOLD_BOUND, memory)
        val connecting = async { owner.connectHttp2(net, example, options.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link = net.open()
        val peer = Http2Peer(link)
        peer.hello(*hello)
        return Rig(net, owner, link, peer, connecting.await().value())
    }

    private fun request(
        method: Method = Method.Get,
        path: String = "/",
        vararg fields: Pair<String, String>,
    ): RequestHead {
        val list = FieldList(BufferFactory.managed())
        for ((n, v) in fields) list.add(FieldName(n), v)
        return RequestHead(method, RequestTarget(path), HttpVersion.Http2, list)
    }

    private fun Rig.requestFrames(): List<Frame> = peer.frames().filter { it.type == Http2Peer.HEADERS }

    /** A dispatcher on a real thread that says when everything dispatched to it has run: the owner's ending work, off the test's thread. */
    private class RealThreadUntilQuiet : CoroutineDispatcher() {
        private val running = AtomicInt(0)
        val quiet = CompletableDeferred<Unit>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            running.incrementAndFetch()
            Dispatchers.Default.dispatch(
                context,
                Runnable {
                    block.run()
                    if (running.decrementAndFetch() == 0) quiet.complete(Unit)
                },
            )
        }
    }

    @Test
    fun anOwnerEndingOnAnotherThreadIsRefusedByTheLinkNotShownAsAContractViolation() =
        runTest {
            val realThread = RealThreadUntilQuiet()
            val rig =
                connected(
                    owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(realThread)),
                )
            val ending = async { rig.owner.shutdown() }
            runCurrent()
            // The owner's ending work woke the connection from its own thread and has nothing left to run: the order is forced, not timed.
            withContext(Dispatchers.Default) { realThread.quiet.await() }
            val refused = assertFailsWith<IllegalStateException> { rig.peer.finish() }
            assertTrue("second thread" in refused.message.orEmpty(), refused.message)
            ending.cancel()
        }

    @Test
    fun theResponseHeadAndBodyAreReadBeforeOurCloseWrite() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            assertFalse(rig.requestFrames().single().endStream, "the request has content: its HEADERS does not end the stream")
            rig.peer.head(1, 200)
            rig.peer.data(1, "early", end = true)
            val response = exchange.response().value()
            assertEquals(200, response.head.status.code)
            val text = StringBuilder()
            assertIs<End.PeerFinished>(response.body.readEach { text.append(readString()) })
            assertEquals("early", text.toString())
            // The server answered whole, and our direction is still open: it carries on.
            exchange.body.write { writeText("late") }.value()
            exchange.body.closeWrite().value()
            val sent = rig.peer.frames().filter { it.type == Http2Peer.DATA }
            assertEquals("late", sent.first().text())
            assertTrue(sent.last().endStream)
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aWriteSuspendsAtWindowZeroAndResumesOnWindowUpdateWithNoTimeSpent() =
        runTest {
            val rig = connected(hello = arrayOf(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 10L))
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            rig.peer.frames()
            val writing = async { exchange.body.write { writeText("y".repeat(100)) } }
            runCurrent()
            val first = rig.peer.frames().filter { it.type == Http2Peer.DATA }
            assertEquals(10, first.sumOf { it.payload.size }, "the window let ten octets through")
            assertFalse(writing.isCompleted, "ninety octets wait for the peer's window")
            rig.peer.windowUpdate(1, 100)
            rig.peer.windowUpdate(0, 100)
            runCurrent()
            writing.await().value()
            assertEquals(
                90,
                rig.peer
                    .frames()
                    .filter { it.type == Http2Peer.DATA }
                    .sumOf { it.payload.size },
            )
            assertEquals(0L, testScheduler.currentTime, "the wait was a wait for the window, not for time")
            exchange.reset(H2StreamCode(H2Code.Cancel))
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun anErrorAnswerWhileAWriteWaitsIsTheResponseAtOnceAndTheWriterEndsWithOurResetNoError() =
        runTest {
            val rig = connected(hello = arrayOf(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 10L))
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            rig.peer.frames()
            val writing = async { exchange.body.write { writeText("y".repeat(100)) } }
            runCurrent()
            assertFalse(writing.isCompleted, "ninety octets wait for the peer's window")
            assertEquals(
                10,
                rig.peer
                    .frames()
                    .filter { it.type == Http2Peer.DATA }
                    .sumOf { it.payload.size },
            )
            rig.peer.head(1, 413)
            rig.peer.data(1, "too big", end = true)
            runCurrent()
            // RFC 9112 §9.5, RFC 9113 §8.1: the answer is the caller's now, and the content that waited is not sent.
            val end = assertIs<End.WeReset>(writing.await().failure())
            assertEquals(H2Code.NoError, end.code)
            val response = exchange.response().value()
            assertEquals(413, response.head.status.code)
            val text = StringBuilder()
            assertIs<End.PeerFinished>(response.body.readEach { text.append(readString()) })
            assertEquals("too big", text.toString())
            rig.peer.windowUpdate(1, 100)
            rig.peer.windowUpdate(0, 100)
            runCurrent()
            val frames = rig.peer.frames()
            assertEquals(0, frames.filter { it.type == Http2Peer.DATA }.size, "nothing more went out after the answer")
            val reset = frames.single { it.type == Http2Peer.RST_STREAM }
            assertEquals(0L, reset.code, "RST_STREAM(NO_ERROR) once the answer was whole")
            assertEquals(0L, testScheduler.currentTime)
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun closeWriteWithTrailersIsHeadersWithEndStream() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            rig.peer.frames()
            exchange.body.write { writeText("body") }.value()
            val trailers = FieldList(BufferFactory.managed()).also { it.add(FieldName("x-sum"), "9") }
            exchange.body.closeWrite(trailers).value()
            val frames = rig.peer.frames()
            assertEquals("body", frames.first { it.type == Http2Peer.DATA }.text())
            val last = frames.last()
            assertEquals(Http2Peer.HEADERS, last.type)
            assertTrue(last.endStream, "the trailing HEADERS ends the stream")
            assertEquals(1, last.stream)
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun trailersFieldsInTheRequestMayNotBeConnectionSpecificOrPseudo() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            val bad = FieldList(BufferFactory.managed()).also { it.add(FieldName("connection"), "close") }
            assertEquals("connection", assertIs<FieldNotAllowed>(exchange.body.closeWrite(bad).failure()).name.text)
            exchange.reset(H2StreamCode(H2Code.Cancel))
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun trailersAreNotReachedUntilTheBodyIsReadToItsEndThenReceived() =
        runTest {
            val rig = connected()
            val call = rig.connection.send(request()).value()
            rig.peer.head(1, 200)
            rig.peer.data(1, "abc")
            rig.peer.trailers(1, "x-sum" to "9")
            val response = call.response().value()
            assertSame(Trailers.NotReached, response.trailers())
            val seen = StringBuilder()
            response.body.readEach { seen.append(readString()) }
            val received = assertIs<Trailers.Received>(response.trailers())
            assertEquals("x-sum", received.fields.name(0).text)
            assertEquals("abc", seen.toString())
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aResponseThatEndsWithItsLastDataHasNoTrailers() =
        runTest {
            val rig = connected()
            val call = rig.connection.send(request()).value()
            rig.peer.head(1, 200)
            rig.peer.data(1, "abc", end = true)
            val response = call.response().value()
            response.body.readEach { }
            assertSame(Trailers.None, response.trailers())
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aRequestWithNoContentEndsItsStreamOnTheHeadersAndAddsTheOriginsHost() =
        runTest {
            val rig = connected()
            val none = rig.connection.send(request()).value()
            val withHost = rig.connection.send(request(fields = arrayOf("host" to "example.test"))).value()
            val frames = rig.requestFrames()
            assertEquals(2, frames.size)
            assertTrue(frames.all { it.endStream }, "a request with no content ends its stream on its HEADERS")
            // The first request's :authority went into the HPACK table (index 62); the second, which had its own Host, is that entry: the same value.
            assertEquals(
                listOf(0x82, 0x87, 0xBE, 0x84),
                frames[1].payload.map {
                    it.toInt() and 0xFF
                },
                "a request with no Host carries the origin's as :authority",
            )
            none.reset(H2StreamCode(H2Code.Cancel))
            withHost.reset(H2StreamCode(H2Code.Cancel))
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aResetWithCancelIsSeenByThePeerAsCodeEightAndEndsBothOfOurDirections() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            rig.peer.frames()
            exchange.reset(H2StreamCode(H2Code.Cancel))
            val rst = rig.peer.frames().single { it.type == Http2Peer.RST_STREAM }
            assertEquals(1, rst.stream)
            assertEquals(Http2Peer.CANCEL.toLong(), rst.code)
            assertEquals(H2Code.Cancel, assertIs<End.WeReset>(exchange.response().failure()).code)
            assertEquals(H2Code.Cancel, assertIs<End.WeReset>(exchange.body.write { writeText("late") }.failure()).code)
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aGoAwayBelowOurStreamIsNotProcessedAndTheStreamAtOrAboveItRunsOn() =
        runTest {
            val rig = connected()
            val first = rig.connection.send(request(path = "/a")).value()
            val second = rig.connection.send(request(path = "/b")).value()
            rig.peer.frames()
            rig.peer.goAway(lastStream = 1, code = 0)
            assertEquals(H2Code.RefusedStream, assertIs<NotProcessed>(second.response().failure()).code)
            rig.peer.head(1, 200, end = true)
            assertEquals(
                200,
                first
                    .response()
                    .value()
                    .head.status.code,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aRefusedStreamIsNotProcessedWhateverTheMethod() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(request(Method.Post, "/upload")).value()
            rig.peer.rst(1, Http2Peer.REFUSED_STREAM)
            assertEquals(H2Code.RefusedStream, assertIs<NotProcessed>(exchange.response().failure()).code)
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aSecondRequestWaitsForTheStreamLimitThenIsBusyAtTheDeadline() =
        runTest {
            val rig =
                connected(
                    Http2Options.Default.withSlotWait(
                        com.ditchoom.io.Deadline
                            .Within(5.seconds),
                    ),
                    Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L,
                )
            val first = rig.connection.send(request(path = "/a")).value()
            val second = async { rig.connection.send(request(path = "/b")) }
            runCurrent()
            assertFalse(second.isCompleted, "the peer allows one stream: the second waits")
            advanceTimeBy(4.seconds)
            runCurrent()
            assertFalse(second.isCompleted)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(HttpBusy.Streams, assertIs<Busy>(second.await().failure()).what)
            first.reset(H2StreamCode(H2Code.Cancel))
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aSecondRequestIsOpenedWhenTheFirstStreamEnds() =
        runTest {
            val rig = connected(hello = arrayOf(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L))
            val first = rig.connection.send(request(path = "/a")).value()
            val second = async { rig.connection.send(request(path = "/b")) }
            runCurrent()
            assertFalse(second.isCompleted)
            rig.peer.head(1, 200, end = true)
            runCurrent()
            assertEquals(
                3,
                second
                    .await()
                    .value()
                    .stream.id,
            )
            first.response().value().close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aCancelledExchangeResetsItsStreamWithCancelAndTheConnectionLives() =
        runTest {
            val rig = connected()
            val running = async { rig.connection.exchange(request(Method.Post, "/upload")) { awaitCancellation() } }
            runCurrent()
            rig.peer.frames()
            running.cancel()
            runCurrent()
            val rst = rig.peer.frames().single { it.type == Http2Peer.RST_STREAM }
            assertEquals(Http2Peer.CANCEL.toLong(), rst.code)
            val next = rig.connection.send(request(path = "/next")).value()
            assertEquals(3, next.stream.id)
            next.reset(H2StreamCode(H2Code.Cancel))
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aBlockThatThrowsResetsOnlyItsStreamWithInternalError() =
        runTest {
            val rig = connected()
            val boom = IllegalStateException("boom")
            val thrown = runCatching { rig.connection.exchange(request(Method.Post, "/upload")) { throw boom } }
            assertSame(boom, thrown.exceptionOrNull())
            val rst = rig.peer.frames().single { it.type == Http2Peer.RST_STREAM }
            assertEquals(Http2Peer.INTERNAL_ERROR.toLong(), rst.code)
            assertEquals(
                3,
                rig.connection
                    .send(request())
                    .value()
                    .stream.id,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aResponseClosedBeforeItsBodyEndedResetsItsStreamWithCancel() =
        runTest {
            val rig = connected()
            val call = rig.connection.send(request()).value()
            rig.peer.head(1, 200)
            rig.peer.data(1, "part")
            val response = call.response().value()
            rig.peer.frames()
            response.close()
            assertEquals(
                Http2Peer.CANCEL.toLong(),
                rig.peer
                    .frames()
                    .single { it.type == Http2Peer.RST_STREAM }
                    .code,
            )
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun anInterimHeadIsToldToTheCallerAndTheFinalOneIsTheResponse() =
        runTest {
            val rig = connected()
            val call = rig.connection.send(request()).value()
            val seen = ArrayList<Int>()
            val waiting = async { call.response { seen.add(it.status.code) } }
            runCurrent()
            rig.peer.interim(1, 103, "link" to "</s.css>")
            rig.peer.head(1, 200, end = true)
            assertEquals(
                200,
                waiting
                    .await()
                    .value()
                    .head.status.code,
            )
            assertEquals(listOf(103), seen)
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun aServerThatPickedNoH2IsTheTransportsTypedFailure() =
        runTest {
            val net = VirtualTransport(VirtualClock())
            val owner = ownerOnTheTest()
            val connecting = async { owner.connectHttp2(net, example, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
            runCurrent()
            net.refuse(NoCommonProtocol(listOf(Http2Alpn)))
            assertEquals(listOf(Http2Alpn), assertIs<NoCommonProtocol>(connecting.await().failure()).offered)
        }

    @Test
    fun aGracefulCloseSendsGoAwayLetsTheStreamFinishThenReportsClean() =
        runTest {
            val rig = connected()
            val call = rig.connection.send(request()).value()
            rig.peer.frames()
            val closing = async { rig.connection.close(Shutdown.Graceful(10.seconds)) }
            runCurrent()
            assertTrue(rig.peer.frames().any { it.type == Http2Peer.GOAWAY }, "GOAWAY goes first: no new streams")
            assertFalse(closing.isCompleted, "the stream in flight is let finish")
            assertIs<End.WeClosed>(rig.connection.send(request()).failure(), "a request after the close began is refused")
            rig.peer.head(1, 200, end = true)
            call.response().value().close()
            runCurrent()
            rig.link.finish()
            assertSame(ShutdownReport.Clean, closing.await())
        }

    @Test
    fun anImmediateCloseNamesTheRequestsItCut() =
        runTest {
            val rig = connected()
            val sent = rig.connection.send(request(path = "/a")).value()
            rig.peer.frames()
            val report = rig.connection.close(Shutdown.Immediate)
            val unfinished = assertIs<HttpUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single())
            assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertEquals(1L, unfinished.requests.single().id)
            assertIs<End>(sent.response().failure())
        }

    /** The injected factory, counting every byte asked of it: what an HTTP/2 connection copies into shows here. */
    private class CountingFactory(
        private val inner: BufferFactory = BufferFactory.managed(),
    ) : BufferFactory by inner {
        var bytesAsked = 0L

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            bytesAsked += size.inWholeBytes
            return inner.allocate(size, byteOrder)
        }
    }

    /**
     * The scripted server sends [total] octets of body on stream 1 as its window allows (the client's first one: 1 MiB), and takes the
     * WINDOW_UPDATEs the client sends as the credit for more. A stall (nothing sendable, nothing credited) fails the test.
     */
    private fun TestScope.serveBody(
        rig: Rig,
        total: Int,
    ): Int {
        var allowed = H2Settings.Default.streamWindow.inWholeBytes
        var sent = 0
        rig.peer.data(1, "first-piece")
        sent += "first-piece".length
        allowed -= "first-piece".length
        while (sent < total) {
            var progressed = false
            while (allowed >= FRAME && sent < total) {
                val last = sent + FRAME >= total
                rig.peer.data(1, FRAME, end = last)
                sent += FRAME
                allowed -= FRAME
                progressed = true
            }
            runCurrent()
            for (f in rig.peer.frames()) {
                if (f.type == Http2Peer.WINDOW_UPDATE && f.stream == 1) {
                    allowed += f.code
                    progressed = true
                }
            }
            if (!progressed) fail("stalled at $sent of $total octets: a kept body holds its own stream window shut")
        }
        return sent
    }

    @Test
    fun aBodyKeptWholeBiggerThanTheWindowIsNotCopiedAndItsWindowKeepsOpening() =
        runTest {
            val memory = CountingFactory()
            val rig = connected(memory = memory)
            val exchange = rig.connection.open(request()).value()
            rig.peer.frames()
            rig.peer.head(1, 200)
            val response = exchange.response().value()
            val copiedBefore = memory.bytesAsked
            val body = 3 * 1024 * 1024
            val kept = async { response.body.retainAll(4.MiB) }
            runCurrent()
            val sent = serveBody(rig, body)
            runCurrent()
            val all = kept.await().value()
            assertEquals(sent.toLong(), all.size.inWholeBytes)
            assertEquals(0L, memory.bytesAsked - copiedBefore, "retaining a body copies none of its octets")
            // The first piece is still what it was after two more windows arrived behind it: its memory was pinned, not reused.
            var first = ""
            all.forEachRun { run -> if (first.isEmpty()) first = run.readText(11) }
            assertEquals("first-piece", first)
            all.close()
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    @Test
    fun joiningAKeptBodyIsTheOneCopy() =
        runTest {
            val memory = CountingFactory()
            val rig = connected(memory = memory)
            val exchange = rig.connection.open(request()).value()
            rig.peer.frames()
            rig.peer.head(1, 200)
            val response = exchange.response().value()
            val kept = async { response.body.retainAll(1.MiB) }
            runCurrent()
            rig.peer.data(1, FRAME, end = true)
            runCurrent()
            val all = kept.await().value()
            val before = memory.bytesAsked
            all.contiguous(memory).freeNativeMemory()
            assertEquals(FRAME.toLong(), memory.bytesAsked - before, "contiguous() copies the body once")
            all.close()
            response.close()
            endAsTheServerDoes(rig.owner, rig.peer)
        }

    private companion object {
        const val FRAME = 16 * 1024

        // What the layer below may hold for the machine (the transport's default is 64 MiB): more than a kept body is.
        const val HOLD_BOUND = 8 * 1024 * 1024
    }
}
