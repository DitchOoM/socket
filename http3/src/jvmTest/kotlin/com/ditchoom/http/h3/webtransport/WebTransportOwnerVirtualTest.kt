@file:OptIn(
    InternalQuicApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.ManualClock
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3GoAway
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.goAwayOf
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.takenOnto
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * WebTransport sessions on the connection that owns them, over real quiche on a virtual clock: a graceful end asks every session
 * to wind down (`WT_DRAIN_SESSION`), takes no new session, and waits for the sessions in flight; one that reaches its limit names
 * the sessions it left as [WebTransportUnfinished]. Each test asserts what the PEER saw, and the order is forced by the pair and a
 * clock the test moves by hand, never slept.
 */
class WebTransportOwnerVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** One session is the first a test's connection has, the other one that is held by an owner of its own. */
    private val twoSessions = WebTransportUse.On(WebTransportLimits.Default.withSessions(2u))

    /** One server connection on an owner and one client connection, each with WebTransport on and one session between them. */
    private class Sessions(
        val pair: VirtualPair,
        val clock: ManualClock,
        val owner: ConnectionScope,
    ) {
        val client = CompletableDeferred<Http3Connection>()
        val clientSession = CompletableDeferred<Http3WebTransportSession>()
        val clientDrain = CompletableDeferred<Outcome<Unit, Failure>>()
        val clientEnd = CompletableDeferred<End>()
        val serverSession = CompletableDeferred<WebTransportSession>()
        val serverDrain = CompletableDeferred<Outcome<Unit, Failure>>()
        val releaseServer = CompletableDeferred<Unit>()
        val releaseClient = CompletableDeferred<Unit>()
        val clientConnectionEnd = CompletableDeferred<Unit>()

        val h3: Http3Connection get() = client.getCompleted()
    }

    private suspend fun CoroutineScope.sessions(
        pair: VirtualPair,
        body: suspend Sessions.() -> Unit,
    ) {
        val clock = ManualClock()
        val config = clock.config().withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val clientQuic = pair.client.connection.public()
        val owner = ConnectionScope(this, config)
        owner.takenOnto(server, OnThrow.Cut)
        val s = Sessions(pair, clock, owner)
        val serving =
            launch {
                server.serveHttp3(
                    config,
                    options = Http3ServerOptions.Default.withWebTransport(twoSessions),
                    onWebTransport = { offer ->
                        offer.accept {
                            s.serverSession.complete(this)
                            val watching = launch { s.serverDrain.complete(awaitDrain()) }
                            s.releaseServer.await()
                            watching.cancel()
                            // The block ends, and the session closes cleanly.
                        }
                    },
                    onRequest = { respond(h3Head(Status.NotFound)) },
                )
            }
        val connecting =
            launch {
                clientQuic.overHttp3(config, webTransport = twoSessions) {
                    s.client.complete(this)
                    withSession(WebTransportRequest(Authority("localhost"), "/wt")) {
                        s.clientSession.complete(this)
                        launch { s.clientDrain.complete(awaitDrain()) }
                        s.clientEnd.complete(awaitEnd())
                    }
                    s.clientConnectionEnd.await()
                }
            }
        try {
            pair.runUntil(within = 30.seconds) { s.serverSession.isCompleted && s.clientSession.isCompleted }
            s.body()
        } finally {
            s.clientConnectionEnd.complete(Unit)
            s.releaseServer.complete(Unit)
            s.releaseClient.complete(Unit)
            connecting.cancel()
            serving.cancel()
        }
    }

    @Test
    fun aClientsGracefulCloseAsksTheServersSessionToDrainAndWaitsForItToEnd() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val closing = async { h3.close(Shutdown.Graceful(60.seconds)) }
                // WT_DRAIN_SESSION is on the CONNECT stream: the server's session learns of it from its peer, not from a GOAWAY.
                pair.runUntil(within = 30.seconds) { serverDrain.isCompleted }
                assertEquals(Outcome.Ok, serverDrain.await(), "the peer's WT_DRAIN_SESSION reached the server")
                // The session goes on: the close waits for it, however long the link runs.
                pair.runFor(2.seconds)
                assertFalse(closing.isCompleted, "the close waits for the session in flight")
                assertSame(SessionState.Draining, clientSession.await().core.state())
                // A session asked for after the goodbye is refused at once, nothing is sent for it.
                val late = async { h3.withSession(WebTransportRequest(Authority("localhost"), "/late")) { } }
                pair.runUntil(within = 30.seconds) { late.isCompleted }
                assertEquals<Any>(
                    WebTransportFailure.ConnectionGoingAway,
                    assertIs<WebTransportRejected>(
                        late.await().fold({ fail("a session on a connection that said goodbye") }, { it }),
                    ).failure,
                    "no new session on a connection that said goodbye",
                )
                releaseServer.complete(Unit)
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                assertEquals(ShutdownReport.Clean, closing.await(), "the session finished in flight: nothing was left")
                assertIs<End.PeerClosed>(clientEnd.await())
            }
        }

    @Test
    fun aServersEndLetsTheSessionInFlightFinish() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val ending = async { owner.shutdown(Shutdown.Graceful(60.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                // The sessions were asked to wind down, and the end still waits for the one in flight.
                pair.runFor(1.seconds)
                assertFalse(ending.isCompleted, "the end waits for the session in flight")
                assertEquals(Outcome.Ok, clientDrain.await())
                releaseServer.complete(Unit)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                assertEquals(ShutdownReport.Clean, ending.await(), "the session finished in flight: nothing was left")
            }
        }

    @Test
    fun aGracefulEndThatReachesItsLimitNamesTheSessionThatDidNotFinish() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val ending = async { owner.shutdown(Shutdown.Graceful(5.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                clock.advance(1.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                // The session is never ended: the limit passes, and the end is cut.
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(ending.await())
                val wt = report.unfinished.filterIsInstance<WebTransportUnfinished>().single()
                assertEquals(UnfinishedWhy.LimitReached, wt.why)
                assertEquals(listOf(QuicStreamId(0)), wt.sessions.map { it.id.connectStream }, "the one session, by its CONNECT stream")
                assertEquals(0, wt.datagramsNotSent)
            }
        }

    @Test
    fun anImmediateCloseNamesTheSessionsInItsReport() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val closing = async { h3.close(Shutdown.Immediate) }
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(closing.await())
                val wt = report.unfinished.filterIsInstance<WebTransportUnfinished>().single()
                assertEquals(listOf(QuicStreamId(0)), wt.sessions.map { it.id.connectStream })
            }
        }

    @Test
    fun aSessionTheConnectionsEndCutBeforeTheCloseIsStillNamedByTheClosesReport() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                // The server's end is immediate: the peer is gone, and the client's session ends with its connection before any close of ours.
                val serverEnding = async { owner.shutdown(Shutdown.Immediate) }
                pair.runUntil(within = 30.seconds) { serverEnding.isCompleted && clientEnd.isCompleted }
                assertIs<End.PeerReset>(clientEnd.await(), "the session was cut by the connection's end, which is no close of it")
                val closing = async { h3.close(Shutdown.Graceful()) }
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(closing.await())
                val wt = report.unfinished.filterIsInstance<WebTransportUnfinished>().single()
                assertEquals(
                    listOf(QuicStreamId(0)),
                    wt.sessions.map { it.id.connectStream },
                    "the session is named though it left the table",
                )
                assertIs<UnfinishedWhy.PeerGone>(wt.why)
            }
        }

    private suspend fun Sessions.holder(scope: CoroutineScope): ConnectionScope =
        ConnectionScope(scope, clock.config().withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher))

    /** A session on [Sessions.h3], which is somebody else's, on an owner of its own. */
    private suspend fun Sessions.heldBy(
        scope: CoroutineScope,
        owner: ConnectionScope,
    ): WebTransportSession {
        val dialing = scope.async { owner.connectWebTransport(h3.webTransportEngine(), Url.Https("https://localhost/held")) }
        pair.runUntil(within = 30.seconds) { dialing.isCompleted }
        return dialing.await().getOrElse { fail("$it") }
    }

    @Test
    fun aHeldSessionThatTheOwnersLimitCutIsNamedInItsReport() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val holder = holder(this@with)
                val session = heldBy(this@with, holder)
                val ending = this@with.async { holder.shutdown(Shutdown.Graceful(5.seconds)) }
                pair.runUntil(within = 30.seconds) { clock.sleepingWithin(5.seconds) }
                clock.advance(5.seconds)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                val left = assertIs<WebTransportSessionCut>(assertIs<ShutdownReport.Incomplete>(ending.await()).unfinished.single())
                assertEquals(UnfinishedWhy.LimitReached, left.why)
                assertIs<End.WeClosed>(session.awaitEnd())
            }
        }

    @Test
    fun aHeldSessionThatWasLostWithItsConnectionIsNoCleanEnd() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val holder = holder(this@with)
                val session = heldBy(this@with, holder)
                val ending = this@with.async { holder.shutdown(Shutdown.Graceful(60.seconds)) }
                pair.runFor(1.seconds)
                assertFalse(ending.isCompleted, "it waits for the session")
                val serverEnding = this@with.async { owner.shutdown(Shutdown.Immediate) }
                pair.runUntil(within = 30.seconds) { serverEnding.isCompleted && ending.isCompleted }
                val left = assertIs<WebTransportSessionCut>(assertIs<ShutdownReport.Incomplete>(ending.await()).unfinished.single())
                assertEquals(session.awaitEnd(), assertIs<UnfinishedWhy.PeerGone>(left.why).end)
            }
        }

    @Test
    fun aHeldSessionThatThePeerClosedInTimeIsClean() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                val holder = holder(this@with)
                val session = heldBy(this@with, holder)
                val ending = this@with.async { holder.shutdown(Shutdown.Graceful(60.seconds)) }
                releaseServer.complete(Unit)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                assertEquals(ShutdownReport.Clean, ending.await())
                assertIs<End.PeerClosed>(session.awaitEnd())
            }
        }

    @Test
    fun aSessionThatEndedBeforeTheCloseIsNotListed() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            sessions(pair) {
                releaseServer.complete(Unit)
                pair.runUntil(within = 30.seconds) { clientEnd.isCompleted }
                val closing = async { h3.close(Shutdown.Graceful(60.seconds)) }
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                assertEquals(ShutdownReport.Clean, closing.await())
            }
        }
}
