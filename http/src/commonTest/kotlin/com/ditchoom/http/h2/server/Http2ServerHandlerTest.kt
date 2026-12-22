@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private val onePlace = Http2ServerOptions.Default.withSettings(H2ServerSettings.Default.withMaxConcurrentStreams(1))

    private fun ConnectionScope.serving(
        net: VirtualTransport,
        options: Http2ServerOptions,
        onRequest: suspend Http2ServerExchange.() -> com.ditchoom.http.Responded,
    ) {
        CoroutineScope(Dispatchers.Unconfined).launch {
            serveHttp2(net, options.withDispatcher(Dispatchers.Unconfined).withWorkers(Dispatchers.Unconfined), onRequest)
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

    @Test
    fun aConnectionWithNoExchangeSaysGoodbyeAfterItsIdleWait() =
        runTest {
            val clock = VirtualClock()
            val net = VirtualTransport(clock)
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val options =
                Http2ServerOptions.Default
                    .withIdleWait(Deadline.Within(30.seconds))
                    .withDispatcher(Dispatchers.Unconfined)
                    .withWorkers(StandardTestDispatcher(testScheduler))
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
        owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
            val begun = answerStreaming(ok) as StreamedAnswer.Begun
            val streamReads =
                object : com.ditchoom.io.ReceiveStream {
                    override val readPolicy: Deadline get() = begun.stream.readPolicy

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
            owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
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
        owner.serving(net, Http2ServerOptions.Default) {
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
            owner.serveHttp2(net, Http2ServerOptions.Default.withDispatcher(Dispatchers.Unconfined).withWorkers(Inline)) {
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
}
