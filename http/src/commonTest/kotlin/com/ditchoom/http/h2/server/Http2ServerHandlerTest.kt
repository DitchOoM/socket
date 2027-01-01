@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2StreamReset
import com.ditchoom.http.h2.Http2
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.Http2ServerOptions
import com.ditchoom.http.serving.onTcp
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What the server io does with a handler's end, on a scripted client and virtual time: whatever way a handler ends, the machine is told it
 * returned (the stream's place is free again), and a connection with nothing to do says goodbye after its idle wait.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2ServerHandlerTest {
    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    // One stream at a time: a place that is not freed makes the next request REFUSED_STREAM.
    private val onePlace = HttpServerOptions.Default.withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(1))

    private fun ConnectionScope.serving(
        net: VirtualTransport,
        options: Http2ServerOptions,
        onRequest: suspend Http2ServerExchange.() -> com.ditchoom.http.Responded,
    ) {
        CoroutineScope(Dispatchers.Unconfined).launch {
            serveHttp2(net, options.withDispatcher(Dispatchers.Unconfined), onRequest)
        }
    }

    private fun refusals(peer: Http2ClientPeer): Int =
        peer.frames().count {
            it.type == Http2Peer.RST_STREAM &&
                it.code == Http2Peer.REFUSED_STREAM.toLong()
        }

    @Test
    fun aHandlerThatThrewFreesItsPlace() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        var calls = 0
        owner.serving(net, onePlace) {
            calls++
            if (calls == 1) error("handler failed")
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        peer.frames()
        peer.request(3, end = true)
        assertEquals(2, calls, "the second request reached a handler: the first one's place was freed")
        assertEquals(0, refusals(peer))
    }

    /** What the handler threw is told: the client hears only INTERNAL_ERROR, and nobody else would ever see the exception. */
    @Test
    fun theObserverHearsWhatAHandlerThrew() {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val net = VirtualTransport(VirtualClock())
        val config =
            TransportConfig.Default
                .withEndWork(Dispatchers.Unconfined)
                .leaked()
                .observe(AllLayers.Warning, recorder)
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
        val thrown = IllegalStateException("handler failed")
        net.watching = config.watch
        owner.serving(net, HttpServerOptions.Default.onTcp()) { throw thrown }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        val reset = peer.frames().single { it.type == Http2Peer.RST_STREAM }
        assertEquals(H2Code.InternalError.wire.toLong(), reset.code)
        val told =
            recorder
                .recording()
                .of(Http2)
                .map { it.fact }
                .filterIsInstance<H2StreamReset>()
                .single()
        assertSame(thrown, assertIs<End.Threw>(told.end).cause)
    }

    @Test
    fun aHandlerThatWasCancelledFreesItsPlace() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        var calls = 0
        owner.serving(net, onePlace) {
            calls++
            if (calls == 1) throw CancellationException("cancelled")
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        peer.frames()
        peer.request(3, end = true)
        assertEquals(2, calls, "the second request reached a handler: the first one's place was freed")
        assertEquals(0, refusals(peer))
    }

    @Test
    fun aHandlerThatAnsweredFreesItsPlaceWhenItReturns() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        var calls = 0
        owner.serving(net, onePlace) {
            calls++
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        for (i in 0 until 5) {
            peer.request(2 * i + 1, end = true)
            peer.frames()
        }
        assertEquals(5, calls)
    }

    private enum class AnswerEnd { NotYet, Clean, Cut }

    /** How many bytes of an answer the client got, and how its stream ended. */
    private class Got(
        val bytes: Int,
        val end: AnswerEnd,
    )

    /**
     * An answer's last write, of [writes], is cancelled when the client has as much of it as its [window] lets out, and the block returns; then the client
     * takes whatever still comes.
     */
    private fun cancelledWith(
        window: Int,
        shape: MessageShape,
        writes: Int = 1,
    ): Got {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val cancel = CompletableDeferred<Unit>()
        owner.serving(net, onePlace) {
            respond(ok) {
                coroutineScope {
                    repeat(
                        writes - 1,
                    ) { launch(start = CoroutineStart.UNDISPATCHED) { writeMessage('a', LONG.bytes, shape).fold({ }, { }) } }
                    val writing = launch(start = CoroutineStart.UNDISPATCHED) { writeMessage('b', LONG.bytes, shape).fold({ }, { }) }
                    cancel.await()
                    writing.cancelAndJoin()
                }
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello(INITIAL_WINDOW to window.toLong())
        // Only the stream's window holds the answer back.
        peer.windowUpdate(0, 2 * LONG)
        peer.request(1, end = true)
        var bytes = 0
        var end = AnswerEnd.NotYet

        fun take() {
            for (frame in peer.frames().filter { it.stream == 1 }) {
                if (frame.type == Http2Peer.DATA) bytes += frame.payload.size
                if (frame.type == Http2Peer.RST_STREAM) {
                    end = AnswerEnd.Cut
                } else if (frame.type in listOf(Http2Peer.DATA, Http2Peer.HEADERS) && frame.endStream) {
                    end = AnswerEnd.Clean
                }
            }
        }
        var turns = 0
        // As many turns as the server needs for what the window lets out; the last one shows that no more comes.
        do {
            val had = bytes
            take()
        } while (bytes > had)
        assertEquals(window, bytes, "$shape: what is out when the write is cancelled")
        cancel.complete(Unit)
        take()
        while (end == AnswerEnd.NotYet) {
            check(turns++ < TURNS) { "$shape: no end after $bytes bytes" }
            peer.windowUpdate(0, LONG / 8)
            peer.windowUpdate(1, LONG / 8)
            take()
        }
        return Got(bytes, end)
    }

    /** The order a real connection cannot be held to: a part of the answer is with the client when its write is cancelled. */
    @Test
    fun anAnswerWhoseWriteWasCancelledWithAPartOutGoesWholeOrIsCut() {
        for (shape in MessageShape.entries) {
            val got = cancelledWith(window = 1000, shape)
            if (got.end == AnswerEnd.Clean) assertEquals(LONG, got.bytes, "$shape: a clean end after a part")
        }
    }

    /** The other order: no byte of it is out. The client gets nothing of it, or all, and an answer without it may end clean. */
    @Test
    fun anAnswerWhoseWriteWasCancelledWithNothingOutNeverEndsAPart() {
        for (shape in MessageShape.entries) {
            val got = cancelledWith(window = 0, shape)
            if (got.end == AnswerEnd.Clean) assertTrue(got.bytes == 0 || got.bytes == LONG, "$shape: a clean end after ${got.bytes} bytes")
        }
    }

    /** Cancelled while it waits behind another write, a part of which is out: the other one goes whole, and the answer ends clean. */
    @Test
    fun aWriteCancelledBehindAnotherLeavesNothingOfItself() {
        for (shape in MessageShape.entries) {
            val got = cancelledWith(window = 1000, shape, writes = 2)
            assertEquals(AnswerEnd.Clean, got.end, "$shape")
            assertEquals(LONG, got.bytes, "$shape")
        }
    }

    /** Cancelled with a part of its own out, the write before it whole: no clean end but after all of both. */
    @Test
    fun aWriteCancelledWithAPartOutBehindAWholeOneGoesWholeOrIsCut() {
        for (shape in MessageShape.entries) {
            val got = cancelledWith(window = LONG + 1000, shape, writes = 2)
            if (got.end == AnswerEnd.Clean) assertEquals(2 * LONG, got.bytes, "$shape: a clean end after a part")
        }
    }

    @Test
    fun aConnectionWithNoExchangeSaysGoodbyeAfterItsIdleWait() =
        runTest {
            val clock = VirtualClock()
            val net = VirtualTransport(clock)
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val options =
                HttpServerOptions.Default.withWaits(ServerWaits.Default.withIdle(30.seconds)).withDispatcher(Dispatchers.Unconfined)
            CoroutineScope(Dispatchers.Unconfined).launch { owner.serveHttp2(net, options) { respond(ok) } }
            val peer = Http2ClientPeer(net.open())
            peer.hello()
            peer.frames()
            runCurrent()
            clock.advance(29.seconds.inWholeNanoseconds)
            runCurrent()
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY }, "not yet idle for its whole wait")
            clock.advance(62.seconds.inWholeNanoseconds)
            runCurrent()
            assertTrue(peer.frames().any { it.type == Http2Peer.GOAWAY }, "the idle connection said goodbye")
        }

    @Test
    fun theIdleWaitBeginsWhenTheLastExchangeEnds() =
        runTest {
            val clock = VirtualClock()
            val net = VirtualTransport(clock)
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val options =
                HttpServerOptions.Default.withWaits(ServerWaits.Default.withIdle(30.seconds)).withDispatcher(Dispatchers.Unconfined)
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Unconfined).launch {
                owner.serveHttp2(net, options) {
                    ready.await()
                    respond(ok)
                }
            }
            val peer = Http2ClientPeer(net.open())
            peer.hello()
            peer.request(1, end = true)
            runCurrent()

            // Each look at the connection has its turn, as with a clock that runs.
            fun pass(seconds: Int) =
                repeat(seconds) {
                    clock.advance(1.seconds.inWholeNanoseconds)
                    runCurrent()
                }
            pass(85)
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY }, "a request that is still answered keeps the connection")
            ready.complete(Unit)
            runCurrent()
            assertEquals(1, peer.headsOn(1, peer.frames()).size, "answered after 85 s")
            pass(29)
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY }, "the exchange ended 29 s ago, which is no whole wait")
            pass(2)
            assertTrue(peer.frames().any { it.type == Http2Peer.GOAWAY }, "31 s after the exchange ended the connection says goodbye")
        }

    // ── Expect: 100-continue (RFC 9110 section 10.1.1) ────────────────────────────────────────────────────────────

    private fun Http2ClientPeer.headsOn(
        stream: Int,
        frames: List<com.ditchoom.http.h2.client.Frame>,
    ) = frames.filter { it.type == Http2Peer.HEADERS && it.stream == stream }

    // A response head's status in the HPACK block: 200 is static-table entry 8 (0x88); 100 is `:status` (name index 8, not indexed) with the
    // Huffman-coded value "100"; a final head ends the stream here (no content), an interim one never does.
    private fun com.ditchoom.http.h2.client.Frame.says(status: String): Boolean =
        when (status) {
            "200" -> payload.contains(0x88.toByte())
            "100" -> payload.contentEquals(byteArrayOf(0x08, 0x82.toByte(), 0x08, 0x01)) && !endStream
            else -> endStream && !payload.contains(0x88.toByte())
        }

    @Test
    fun aHandlerThatReadsTheContentOfAnExpectingRequestSends100Continue() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            request.body.readEach { }
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", "expect" to "100-continue", end = false)
        val first = peer.headsOn(1, peer.frames())
        assertEquals(1, first.count { it.says("100") }, "100 Continue went out when the handler first read: $first")
        assertTrue(first.none { it.says("200") })
        peer.data(1, "body", end = true)
        assertEquals(1, peer.headsOn(1, peer.frames()).count { it.says("200") }, "then the final answer")
    }

    @Test
    fun aHandlerThatAnswersWithoutReadingNeverSends100Continue() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        // The handler is still deciding when the request's head has been flushed: an invitation sent now would be sent for nothing.
        val decided = kotlinx.coroutines.CompletableDeferred<Unit>()
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            decided.await()
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", "expect" to "100-continue", end = false)
        val waiting = peer.headsOn(1, peer.frames())
        assertTrue(waiting.none { it.says("100") }, "no 100 while the handler has not asked for the content: $waiting")
        decided.complete(Unit)
        val answered = peer.headsOn(1, peer.frames())
        assertTrue(answered.none { it.says("100") }, "no 100 for content nobody reads: $answered")
        assertEquals(1, answered.count { it.says("200") })
    }

    @Test
    fun aReadAfterTheFinalHeadSendsNo100Continue() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val flushed = kotlinx.coroutines.CompletableDeferred<Unit>()
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            respond(ok) {
                // The final head is flushed when [flushed] completes; the request's content is still owed.
                flushed.await()
                request.body.readEach { }
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", "expect" to "100-continue", end = false)
        val first = peer.headsOn(1, peer.frames())
        assertEquals(1, first.count { it.says("200") }, "the final head went out: $first")
        flushed.complete(Unit)
        val later = peer.headsOn(1, peer.frames())
        assertTrue((first + later).none { it.says("100") }, "no 100 after a final head: $first $later")
        peer.data(1, "body", end = true)
        assertTrue(peer.headsOn(1, peer.frames()).none { it.says("100") })
    }

    // A tunnel (`acceptTunnel`) answers with `answerStreaming` and then reads the request's content through the stream, not through the
    // request body view: it must never be invited with a 100, whatever the request's `expect` says (a POST here: the peer has no CONNECT).
    @OptIn(
        com.ditchoom.http.InternalHttpApi::class,
        com.ditchoom.io.InternalIoApi::class,
        com.ditchoom.io.ExperimentalIoApi::class,
        com.ditchoom.http.ExperimentalHttpApi::class,
    )
    @Test
    fun aStreamedAnswerOfAnExpectingRequestSendsNo100ContinueWhenItsContentIsRead() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            val begun = answerStreaming(ok) as StreamedAnswer.Begun
            val streamReads =
                object : com.ditchoom.io.ReceiveStream {
                    override val readPolicy: Deadline get() = Deadline.UntilClosed

                    @com.ditchoom.io.InternalIoApi
                    override val scopedReads get() = begun.stream.scopedReads
                }
            streamReads.readEach { }
            begun.stream.closeWrite()
            begun.stream.ended()
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", "expect" to "100-continue", end = false)
        val every = peer.frames()
        val first = peer.headsOn(1, every)
        assertEquals(1, first.count { it.says("200") }, "the tunnel's head went out: $first of ${every.map { it.type to it.stream }}")
        peer.data(1, "body", end = true)
        val all = first + peer.headsOn(1, peer.frames())
        assertTrue(all.none { it.says("100") }, "no 100 for a tunnel's reads: $all")
    }

    // Both orders of "the first read" and "the final answer" inside ONE flush window (the handler's two coroutines both run before the
    // connection's lane flushes, which is what the peer's frames() call forces): the lane applies the answer first, so no 100 follows it.
    @Test
    fun aFirstReadAndAFinalAnswerInOneFlushNeverPutThe100AfterTheFinalHead() {
        for (readFirst in listOf(true, false)) {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            owner.serving(net, HttpServerOptions.Default.onTcp()) {
                coroutineScope {
                    if (readFirst) launch { request.body.readEach { } }
                    val answered = respond(ok)
                    if (!readFirst) launch { request.body.readEach { } }
                    answered
                }
            }
            val peer = Http2ClientPeer(net.open())
            peer.hello()
            peer.request(1, "POST", "/", "expect" to "100-continue", end = false)
            val heads = peer.headsOn(1, peer.frames())
            val final = heads.indexOfFirst { it.says("200") }
            assertTrue(final >= 0, "answered (readFirst=$readFirst): $heads")
            assertTrue(
                heads.withIndex().none { (i, f) -> i > final && f.says("100") },
                "no 100 after the final head (readFirst=$readFirst): $heads",
            )
        }
    }

    @Test
    fun aRequestWithoutExpectGetsNo100ContinueWhenRead() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            request.body.readEach { }
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", end = false)
        peer.data(1, "body", end = true)
        assertTrue(peer.headsOn(1, peer.frames()).none { it.says("100") })
    }

    @Test
    fun anUnknownExpectationIsAnswered417AndTheHandlerNeverRuns() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        var calls = 0
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            calls++
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, "POST", "/", "expect" to "100-continue, bogus", end = false)
        val heads = peer.headsOn(1, peer.frames())
        assertEquals(0, calls)
        assertEquals(1, heads.count { it.says("417") }, "417 Expectation Failed: $heads")
    }

    @Test
    fun aHandlerCannotSend100ContinueItself() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        var refused: com.ditchoom.outcome.Failure? = null
        owner.serving(net, HttpServerOptions.Default.onTcp()) {
            interim(ResponseHead(Status.Continue, HttpVersion.Http2, Fields.Empty)).fold({ }, { refused = it })
            respond(ok)
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        peer.frames()
        assertTrue(refused is com.ditchoom.http.StatusNotAllowedHere, "refused: $refused")
    }

    /** Runs what it is given at once, inside the call that resumes it. */
    private object Inline : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    // The handler goes on the moment its first head is answered, and asks for the next one before the lane's flush returns from answering:
    // no ask is lost, so the handler is never left waiting.
    @Test
    fun interimHeadsAskedOneRightAfterTheOtherAreAllAnswered() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val answered = ArrayList<Int>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            owner.serveHttp2(net, HttpServerOptions.Default.withDispatcher(Dispatchers.Unconfined)) {
                for (code in listOf(103, 102, 103)) {
                    interim(ResponseHead(Status(code), HttpVersion.Http2, Fields.Empty)).fold({ answered += code }, { error("$code: $it") })
                }
                respond(ok)
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        val heads = peer.headsOn(1, peer.frames())
        assertEquals(listOf(103, 102, 103), answered, "the interim heads answered")
        assertEquals(4, heads.size, "three interim heads and the final one: $heads")
        assertTrue(heads.last().says("200"), "the final head is last: $heads")
    }

    private companion object {
        /** SETTINGS_INITIAL_WINDOW_SIZE (RFC 9113 section 6.5.2). */
        const val INITIAL_WINDOW = 4
        const val LONG = 256 * 1024
        const val TURNS = 1000
    }
}
