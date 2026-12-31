@file:OptIn(
    InternalQuicApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    EngineApi::class,
    InternalSocketApi::class,
    ExperimentalHttpApi::class,
    ExperimentalIoApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3GoAway
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.BoundHttp3
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.NoneEarly
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.listenedOn
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the HTTP/3 server from `bindHttp3` does with its connections when it stops, drains or is cancelled, over real quiche on a virtual
 * clock. The same rules as `Http2ServerStopAcceptingTest`, which has the HTTP/2 server on a fake network: here a [BoundHttp3] is
 * served on a one-connection listener, and each test asserts what the client saw.
 */
class Http3ServedGroupsVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private fun chunk(text: String) =
        BufferFactory.deterministic().allocate(text.length.bytes).also {
            it.writeText(text, Utf8.Strict)
            it.resetForRead()
        }

    /** A listener that offers the one connection it was given, and serves until that connection's handler returned. */
    private class Offered(
        private val connection: QuicConnection,
    ) : QuicListener<QuicConnection> {
        var stopped = false

        override val port: Port get() = Port(4433)

        override suspend fun accept(wait: Deadline): QuicAccept<QuicConnection> = QuicAccept.StoppedAccepting

        override suspend fun serve(
            group: (ConnectionArrival) -> ConnectionScope,
            onDrain: suspend QuicConnection.() -> Unit,
            handler: suspend QuicConnection.() -> Unit,
        ) = coroutineScope { launch { connection.handler() } }.let { }

        override suspend fun stopAccepting() {
            stopped = true
        }

        override suspend fun closeAll(): ShutdownReport = ShutdownReport.Clean
    }

    private class Run(
        val pair: VirtualPair,
        val clock: ManualClock,
        val owner: ConnectionScope,
        val others: ConnectionScope,
        val listener: Offered,
        val bound: BoundHttp3,
        val serving: Job,
    ) {
        val connection = CompletableDeferred<Http3Connection>()
        val slowStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val clientEnd = CompletableDeferred<Unit>()
        var slowStatus = -1
        var slowBody = ""

        val h3: Http3Connection get() = connection.getCompleted()
    }

    /**
     * A bound server serving one connection, which [toOthers] gives to an owner of its own or leaves to the server's group, and one client on
     * it, which asks "/slow" at once. Everything it started is cancelled however [body] ends.
     */
    private suspend fun CoroutineScope.served(
        pair: VirtualPair,
        toOthers: Boolean,
        body: suspend Run.() -> Unit,
    ) {
        val clock = ManualClock()
        val config = clock.config().withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val client = pair.client.connection.public()
        val owner = ConnectionScope(this, config)
        val others = owner.group(config, OnThrow.Cut)
        val offered = Offered(server)
        val listener = owner.listenedOn(offered, OnThrow.Cut).getOrElse { error("$it") }
        val bound = BoundHttp3(listener, owner.group(config, OnThrow.Cut), config, Http3ServerOptions.Default, NoneEarly)
        lateinit var run: Run
        val serving =
            launch {
                bound.serve(group = { if (toOthers) others else it.owner }) {
                    when (request.head.target.text) {
                        "/slow" -> {
                            run.slowStarted.complete(Unit)
                            run.release.await()
                            respond(h3Head(Status(200), Fields.Empty), chunk("finished"))
                        }
                        else -> respond(h3Head(Status(200)))
                    }
                }
            }
        run = Run(pair, clock, owner, others, offered, bound, serving)
        val requesting =
            launch {
                client.overHttp3(config) {
                    run.connection.complete(this)
                    try {
                        val response =
                            request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/slow")))
                        val full =
                            response.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        run.slowStatus = response.status.code
                        run.slowBody = full.readText(full.remaining())
                        full.freeIfNeeded()
                        response.close()
                    } catch (e: Http3TransportException) {
                        // A close that cuts the request: the test reads that the answer never came.
                    }
                    run.clientEnd.await()
                }
            }
        try {
            run.body()
        } finally {
            run.clientEnd.complete(Unit)
            run.release.complete(Unit)
            requesting.cancel()
            serving.cancel()
            // The ends on the owner's clock are the test's: nothing is left to end on another thread when the pair stops.
            val ending = async { owner.shutdown(Shutdown.Immediate) }
            clock.advance(1.hours)
            pair.runUntil(within = 30.seconds) { ending.isCompleted }
        }
    }

    @Test
    fun aConnectionOfAnotherOwnerIsToldGoodbyeWhenTheServerDrainsAndIsNotEnded() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            served(pair, toOthers = true) {
                pair.runUntil(within = 30.seconds) { slowStarted.isCompleted }
                val draining = async { bound.drain(2.seconds, Shutdown.Graceful(7.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                assertEquals(goAwayOf((1L shl 62) - 4), h3.goAway.value, "the other owner's connection was told goodbye")
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { draining.isCompleted }
                assertEquals(ShutdownReport.Clean, draining.await(), "no connection of its own group was left")
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                assertEquals(goAwayOf(4L), h3.goAway.value, "the second goodbye names the first stream the server did not see")
                assertTrue(listener.stopped, "the drain stops accepting")
                pair.runFor(10.seconds)
                assertEquals(-1, slowStatus, "its request is not cut: the connection is its owner's")
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { slowStatus != -1 }
                assertEquals("finished", slowBody)
            }
        }

    @Test
    fun aDrainEndsTheServersOwnGroupAndReportsTheRequestItCutAtTheLimit() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            served(pair, toOthers = false) {
                pair.runUntil(within = 30.seconds) { slowStarted.isCompleted }
                val draining = async { bound.drain(2.seconds, Shutdown.Graceful(7.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived }
                assertFalse(draining.isCompleted, "the request in flight holds the drain")
                clock.advance(2.seconds)
                pair.runFor(1.seconds)
                clock.advance(7.seconds)
                pair.runUntil(within = 30.seconds) { draining.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(draining.await(), "a request was cut at the limit and the report says so")
                val http3 = report.unfinished.filterIsInstance<HttpUnfinished>().single()
                assertEquals(UnfinishedWhy.LimitReached, http3.why)
                assertEquals(1, http3.requests.size)
                assertTrue(listener.stopped)
            }
        }

    @Test
    fun aCancelledServeStopsAcceptingAndTheRequestInFlightIsAnswered() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            served(pair, toOthers = false) {
                pair.runUntil(within = 30.seconds) { slowStarted.isCompleted }
                serving.cancelAndJoin()
                pair.runUntil(within = 30.seconds) { listener.stopped && h3.goAway.value != Http3GoAway.NotReceived }
                assertEquals(goAwayOf((1L shl 62) - 4), h3.goAway.value, "the connection is told the server is going")
                assertEquals(-1, slowStatus)
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { slowStatus != -1 }
                assertEquals(200, slowStatus)
                assertEquals("finished", slowBody, "the request in flight finished whole")
            }
        }
}
