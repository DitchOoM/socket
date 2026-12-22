package com.ditchoom.http.h2.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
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
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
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
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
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

    private fun Outcome<*>.mustSucceed() {
        fold({ }, { throw AssertionError("expected the write to succeed, it failed with $it") })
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

    @Test
    fun aStreamedAnswerWhoseLastWriteIsACodecWriteIsComplete() {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        owner.serving(net, onePlace) {
            respond(ok) {
                write { writeText("ab") }.mustSucceed()
                write("cd", TwoLetters).mustSucceed() // the block ends right after a codec write: the end must not overtake it
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello()
        peer.request(1, end = true)
        val data = peer.frames().filter { it.type == Http2Peer.DATA && it.stream == 1 }
        assertEquals("abcd", data.joinToString("") { it.payload.decodeToString() }, "every byte of the answer reached the client")
        assertTrue(data.last().endStream, "and the end of the stream came after them")
    }

    @Test
    fun aConnectionWithNoExchangeSaysGoodbyeAfterItsIdleWait() =
        runTest {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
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
            advanceTimeBy(29.seconds)
            runCurrent()
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY }, "not yet idle for its whole wait")
            advanceTimeBy(62.seconds)
            runCurrent()
            assertTrue(peer.frames().any { it.type == Http2Peer.GOAWAY }, "the idle connection said goodbye")
        }
}
