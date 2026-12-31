@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.WaitOutOfRange
import com.ditchoom.http.client.raw
import com.ditchoom.http.h2.H2Flood
import com.ditchoom.http.h2.H2Flooded
import com.ditchoom.http.h2.H2Refused
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2Violation
import com.ditchoom.http.h2.Http2
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.SendProgress
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * [Http2ServerOptions.writeWait]: a client whose windows are open and that takes no byte of what is written to it is cut, and one that takes
 * the content however slowly is served to the end. In virtual time; the client's side of the connection is a [FakeTcpConnection] that is told
 * when to take what the server sends.
 */
class Http2ServerWriteWaitTest {
    /** A connection that says to the byte how much of its writes went out, as the engines of the JVM, Android and Linux do. */
    private class Counting(
        private val connection: TcpConnection,
    ) : TcpConnection by connection,
        SendProgress {
        var sent = 0L

        override suspend fun sendProgress(): Long = sent
    }

    /** One response of [CONTENT] octets to a client with windows for all of it, whose link stopped taking anything at [stoppedAt]. */
    private inner class Stalled(
        val link: FakeTcpConnection,
        val counted: Counting,
        val stoppedAt: Long,
        /** How the handler's writes ended, and when. */
        val handler: Deferred<Pair<Failure?, Long>>,
        /** How many octets of the content the client read, once its body ended. */
        val received: Deferred<Pair<End, Int>>,
        val recorder: Recorder<*>,
    ) {
        /** Lets the link take the piece it holds and nothing after it. */
        fun takeOne() {
            link.resumeSends()
            link.stallSends()
        }

        fun facts() = recorder.recording().of(Http2).map { it.fact }
    }

    private suspend fun TestScope.stalled(
        options: Http2ServerOptions = Http2ServerOptions.Default,
        counts: Boolean = false,
    ): Stalled {
        val net = FakeNetwork(this)
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val config = net.config(TransportConfig.Default.leaked().observe(AllLayers.Warning, recorder))
        val thread = StandardTestDispatcher(testScheduler)
        val link = CompletableDeferred<Pair<FakeTcpConnection, Counting>>()
        val stopped = CompletableDeferred<Long>()
        val ended = CompletableDeferred<Pair<Failure?, Long>>()
        net.host("server.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = config) {
                        serve {
                            val fake = this as FakeTcpConnection
                            val counting = Counting(this)
                            link.complete(fake to counting)
                            val transport = if (counts) counting.transport(config) else transport(config)
                            ConnectionScope(backgroundScope, config)
                                .serveHttp2(transport, options.withDispatcher(thread).withWorkers(thread)) {
                                    respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) {
                                        fake.stallSends()
                                        stopped.complete(currentTime)
                                        var why: Failure? = null
                                        repeat(CONTENT / BLOCK.length) {
                                            if (why == null) why = write { writeText(BLOCK) }.fold({ null }, { it })
                                        }
                                        ended.complete(why to currentTime)
                                    }
                                }.let { }
                        }
                    }.let { }
            }
        }
        val dialing = net.config(TransportConfig.Default.leaked())
        val client =
            ConnectionScope(backgroundScope, dialing)
                .connectHttp2(
                    net.transport(Dial("server.test", 80), ClientTls.Plaintext, config = dialing),
                    Origin.Http("server.test"),
                    Http2Options.Default
                        .withDispatcher(thread)
                        .withSettings(H2Settings.Default.withStreamWindow(8.MiB).withConnectionWindow(8.MiB)),
                ).fold({ it }, { fail("no connection: $it") })
        val received =
            async {
                client.send(RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, Fields.Empty)).fold(
                    { call ->
                        call.response().fold(
                            { response ->
                                var octets = 0
                                val end =
                                    response.body.readEach {
                                        octets += remaining
                                        skip()
                                    }
                                response.close()
                                end to octets
                            },
                            { (it.raw() as End) to 0 },
                        )
                    },
                    { (it.raw() as End) to 0 },
                )
            }
        val (fake, counting) = link.await()
        return Stalled(fake, counting, stopped.await(), ended, received, recorder)
    }

    private fun Stalled.assertCut(
        since: Long,
        by: Pair<Failure?, Long>,
    ) {
        assertEquals(H2Violation.Abuse.SendStall, by.first, "the handler's write says why")
        assertTrue(by.second - since in 60_000L..75_000L, "cut ${by.second - since} ms after the last byte was taken")
        val told = facts().filterIsInstance<H2Flooded>().single()
        assertEquals(H2Flood.SendStall, told.row)
        assertEquals(60_000L, told.limit)
        assertTrue(told.count in 60_000L..75_000L, "$told")
        assertEquals(H2Violation.Abuse.SendStall, facts().filterIsInstance<H2Refused>().single().refusal)
    }

    @Test
    fun aClientThatTakesNothingIsCutAndTheHandlerAndTheObserverHearWhy() =
        runTest(timeout = 60.seconds) {
            val stalled = stalled()
            stalled.assertCut(stalled.stoppedAt, stalled.handler.await())
        }

    @Test
    fun aClientThatTakesOnePieceEveryFiftySecondsIsServedToTheEnd() =
        runTest(timeout = 60.seconds) {
            val stalled = stalled()
            while (!stalled.received.isCompleted) {
                delay(50.seconds)
                stalled.takeOne()
            }
            assertEquals(End.PeerFinished to CONTENT, stalled.received.await())
            assertTrue(currentTime - stalled.stoppedAt > 5.minutes.inWholeMilliseconds, "it took $currentTime ms, many waits")
            assertEquals(emptyList(), stalled.facts().filterIsInstance<H2Flooded>())
        }

    /** The handler is done long before the client has everything, so the connection carries no exchange while the end of the answer waits. */
    @Test
    fun aClientThatHasNotTakenTheEndOfItsAnswerIsNotIdle() =
        runTest(timeout = 60.seconds) {
            val stalled = stalled(Http2ServerOptions.Default.withIdleWait(Deadline.Within(5.seconds)))
            while (!stalled.received.isCompleted) {
                delay(50.seconds)
                stalled.takeOne()
            }
            assertEquals(End.PeerFinished to CONTENT, stalled.received.await())
        }

    @Test
    fun aClientThatTakesOneByteEveryFiftySecondsOfAPieceIsNotCutUntilItStops() =
        runTest(timeout = 60.seconds) {
            val stalled = stalled(counts = true)
            repeat(100) {
                delay(50.seconds)
                stalled.counted.sent++
            }
            assertTrue(!stalled.handler.isCompleted, "after ${100 * 50} s with one byte in each fifty the response goes on")
            val stoppedAt = currentTime
            stalled.assertCut(stoppedAt, stalled.handler.await())
        }

    @Test
    fun aServerWithNoWaitForItsClientsKeepsOneThatTakesNothing() =
        runTest(timeout = 60.seconds) {
            val stalled = stalled(Http2ServerOptions.Default.withWriteWait(Deadline.UntilClosed))
            delay(60.minutes)
            assertTrue(!stalled.handler.isCompleted)
            stalled.link.resumeSends()
            assertEquals(End.PeerFinished to CONTENT, stalled.received.await())
        }

    @Test
    fun aWaitIsAboveZero() {
        assertFailsWith<WaitOutOfRange> { Http2ServerOptions.Default.withWriteWait(Deadline.Within(0.milliseconds)) }.let { }
        assertIs<Deadline.Within>(Http2ServerOptions.Default.writeWait).let { assertEquals(60.seconds, it.duration) }
    }

    private companion object {
        val BLOCK = "x".repeat(16 * 1024)
        const val CONTENT = 1024 * 1024
    }
}
