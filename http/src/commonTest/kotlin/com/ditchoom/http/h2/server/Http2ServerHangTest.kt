@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, EngineApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.Http2ServerOptions
import com.ditchoom.http.serving.asClocks
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Every way an HTTP/2 served stream can end while its handler writes the response: the write always answers (a piece lent is given back)
 * and the handler returns, so its place is free again. Scripted client, virtual link, forced order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2ServerHangTest {
    private val onePlace = HttpServerOptions.Default.withHttp2(H2ServerSettings.Default.withMaxConcurrentStreams(1))

    private fun ok(
        status: Status = Status.Ok,
        vararg fields: Pair<String, String>,
    ): ResponseHead {
        val list = FieldList(BufferFactory.managed())
        for ((n, v) in fields) list.add(FieldName(n), v)
        return ResponseHead(status, HttpVersion.Http2, list)
    }

    private fun ConnectionScope.serving(
        net: VirtualTransport,
        options: Http2ServerOptions,
        onRequest: suspend Http2ServerExchange.() -> Responded,
    ) {
        CoroutineScope(Dispatchers.Unconfined).launch {
            serveHttp2(net, options.withDispatcher(Dispatchers.Unconfined), onRequest)
        }
    }

    private fun refusals(peer: Http2ClientPeer): Int =
        peer.frames().count { it.type == Http2Peer.RST_STREAM && it.code == Http2Peer.REFUSED_STREAM.toLong() }

    private class Rig(
        val owner: ConnectionScope,
        val peer: Http2ClientPeer,
    )

    @Test
    fun aBodyWrittenForHeadIsDroppedAndFor204Or304RefusedTheWriteAnswersAndTheHandlerReturns() {
        for ((method, status) in listOf("HEAD" to Status.Ok, "GET" to Status.NoContent, "GET" to Status.NotModified)) {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            var returned = 0
            val answers = ArrayList<Outcome<Unit, Failure>>()
            owner.serving(net, onePlace) {
                val sent =
                    respond(ok(status)) {
                        answers.add(write { writeText("a body that must not be sent") })
                        answers.add(write { writeText("and another") })
                    }
                returned++
                sent
            }
            val peer = Http2ClientPeer(net.open())
            peer.hello()
            // One place, fifty requests: a handler that never returned would keep the place and the rest would be refused.
            for (i in 0 until 50) {
                peer.request(2 * i + 1, method, end = true)
                val frames = peer.frames()
                assertTrue(frames.none { it.type == Http2Peer.DATA && it.payload.isNotEmpty() }, "$method $status: no body on the wire")
            }
            assertEquals(50, returned, "$method $status: every handler returned")
            assertEquals(0, refusals(peer), "$method $status: no stream was refused for want of a place")
            for (answer in answers) {
                val why = answer.fold({ null }, { it })
                if (method == "HEAD") {
                    assertEquals(null, why, "$method $status: the write is taken and dropped")
                } else {
                    val mismatch = assertIs<LengthMismatch>(why, "$method $status: the write is refused, as every version refuses it")
                    assertEquals(0L, mismatch.declared)
                }
            }
        }
    }

    private fun waitingHandler(
        windowZero: Boolean = true,
        reply: ResponseHead = ok(),
        onWrite: (Outcome<Unit, Failure>) -> Unit,
        returned: () -> Unit,
    ): Pair<Rig, VirtualTransport> {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        owner.serving(net, onePlace) {
            try {
                val sent =
                    respond(reply) {
                        onWrite(write { writeText("held back by the window") })
                    }
                sent
            } finally {
                // However the handler ended (it returned, or its scope was cancelled), it is not waiting any more.
                returned()
            }
        }
        val peer = Http2ClientPeer(net.open())
        if (windowZero) peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L) else peer.hello()
        return Rig(owner, peer) to net
    }

    @Test
    fun aResetFromThePeerWithEveryCodeEndsAWaitingWriteAndFreesThePlace() {
        for (code in 0..13) {
            var answer: Outcome<Unit, Failure>? = null
            var returned = false
            val (rig, _) = waitingHandler(onWrite = { answer = it }, returned = { returned = true })
            rig.peer.request(1, "GET", end = true)
            rig.peer.frames()
            assertTrue(answer == null, "RST($code): the window is zero, the write waits")
            rig.peer.rst(1, code)
            rig.peer.frames()
            assertTrue(answer != null && returned, "RST($code): the write answered and the handler returned")
            assertEquals(H2Code.decode(code.toLong()), assertIs<End.PeerReset>(answer!!.fold({ null }, { it })).code)
        }
    }

    @Test
    fun aLinkThatEndedEndsAWaitingWrite() {
        var answer: Outcome<Unit, Failure>? = null
        var returned = false
        val (rig, _) = waitingHandler(onWrite = { answer = it }, returned = { returned = true })
        rig.peer.request(1, "GET", end = true)
        rig.peer.frames()
        rig.peer.finish()
        rig.peer.frames()
        assertTrue(answer != null && returned, "the link ended: the write answered and the handler returned")
    }

    @Test
    fun contentLongerThanItsContentLengthEndsTheWriteWithOurResetAndTheHandlerReturns() {
        var answer: Outcome<Unit, Failure>? = null
        var returned = false
        val (rig, _) =
            waitingHandler(
                windowZero = false,
                reply = ok(Status.Ok, "content-length" to "3"),
                onWrite = { answer = it },
                returned = { returned = true },
            )
        rig.peer.request(1, "GET", end = true)
        val frames = rig.peer.frames()
        assertTrue(answer != null && returned, "content too long: the write answered and the handler returned")
        assertEquals(H2Code.InternalError, assertIs<End.WeReset>(answer!!.fold({ null }, { it })).code)
        assertTrue(
            frames.any { it.type == Http2Peer.RST_STREAM && it.code == Http2Peer.INTERNAL_ERROR.toLong() },
            "the client never reads the cut content as complete: RST_STREAM(INTERNAL_ERROR)",
        )
    }

    // The row of the table of endings that was missing: the server itself shuts down (its owner's immediate end) while a handler's write waits.
    // The owner's end runs on the test's thread (the link is driven from one thread): the write answers with the link's end and the handler returns.
    @Test
    fun theServersShutdownWhileAWriteWaitsAnswersTheWriteAndTheHandlerReturns() =
        runTest {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val options = onePlace.withDispatcher(Dispatchers.Unconfined)
            val answered = CompletableDeferred<Outcome<Unit, Failure>>()
            val returned = CompletableDeferred<Unit>()
            val core =
                ServedCore(
                    net,
                    options,
                    Deadline.UntilClosed,
                    {
                        try {
                            respond(ok()) { answered.complete(write { writeText("held back by the window") }) }
                        } finally {
                            returned.complete(Unit)
                        }
                    },
                    owner.onThrow,
                    HandlerRunner(Dispatchers.Unconfined),
                )
            CoroutineScope(Dispatchers.Unconfined).launch { core.serveOn(owner).let { } }
            val peer = Http2ClientPeer(net.open())
            peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            peer.request(1, "GET", end = true)
            peer.frames()
            assertTrue(!answered.isCompleted, "the window is zero: the write waits")
            owner.shutdown(Shutdown.Immediate)
            peer.frames()
            assertTrue(returned.isCompleted, "the handler returned")
            assertTrue(answered.isCompleted, "the write answered (a cancelled write answers nothing)")
            assertTrue(core.leftItsOwner(), "the connection left its owner")
        }

    // The owner's end asks between the connection's place and its session's first look: the end waits for the run, which must tell it.
    @Test
    fun anEndAskedBeforeTheSessionLooksIsToldByTheRunThatFollows() =
        runTest {
            for (how in listOf(Shutdown.Immediate, Shutdown.Graceful(30.seconds))) {
                val clock = VirtualClock()
                val config = TransportConfig.Default.withEndWork(Dispatchers.Unconfined).withClocks(clock.asClocks())
                val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
                val ending = CompletableDeferred<ShutdownReport>()
                val net = VirtualTransport(clock)
                val asksWhenBegun =
                    object : Transport by net {
                        override fun replay(): Replaying {
                            CoroutineScope(Dispatchers.Unconfined).launch { ending.complete(owner.shutdown(how)) }
                            assertTrue(!ending.isCompleted, "$how: the connection has its place, so the end waits for its run")
                            return net.replay()
                        }
                    }
                val options = HttpServerOptions.Default.withDispatcher(Dispatchers.Unconfined)
                val served = owner.serveHttp2(asksWhenBegun, options) { respond(ok()) }
                assertTrue(served.fold({ true }, { false }), "$how: it ran, and its run answered")
                assertTrue(ending.isCompleted, "$how: the owner's end came back")
            }
        }

    // A graceful end whose asker was cancelled while it waited for the link: the connection must still leave its owner when the link ends.
    @Test
    fun aGracefulEndCancelledWhileItWaitsStillLeavesTheOwnerWhenTheLinkEnds() =
        runTest {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val options = HttpServerOptions.Default.withDispatcher(Dispatchers.Unconfined)
            val core =
                ServedCore(
                    net,
                    options,
                    Deadline.UntilClosed,
                    { respond(ok()) { write { writeText("held back by the window") } } },
                    owner.onThrow,
                    HandlerRunner(Dispatchers.Unconfined),
                )
            CoroutineScope(Dispatchers.Unconfined).launch { core.serveOn(owner).let { } }
            val peer = Http2ClientPeer(net.open())
            peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            peer.request(1, "GET", end = true)
            peer.frames()
            val ending = async { core.graceful(30.seconds) }
            runCurrent()
            assertTrue(!ending.isCompleted, "a stream is in flight: the end waits for it")
            ending.cancel()
            runCurrent()
            assertTrue(!core.leftItsOwner(), "the link is still up: the connection is still held")
            peer.finish()
            peer.frames()
            runCurrent()
            assertTrue(core.leftItsOwner(), "the link ended: the connection left its owner")
        }
}
