@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.queue
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.quic.quiche.core.edge.End as PairEnd

/**
 * What a session's end does with the streams its block finished, over real quiche on a virtual clock with 60 ms each way: they arrive whole before the
 * peer hears of the end, on both sides, and an end that cannot have that says so when its limit passes. Time is only the pair's.
 */
class WebTransportFinishVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private class Filler(
        private val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            repeat(size) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = throw UnsupportedOperationException()
    }

    /** What the reader of the one stream heard. */
    private class Heard {
        var bytes = 0L
        var finished = 0
        val end = CompletableDeferred<Failure>()
        val sessionEnd = CompletableDeferred<End>()
    }

    /** One connection with a client and a server role in it, each on the pair's time. */
    private class Both(
        val pair: VirtualPair,
        val scope: CoroutineScope,
        val h3: Http3Connection,
        val quic: QuicConnection,
        val config: TransportConfig,
        val heard: Heard,
    )

    /** Opens a stream, writes [size] bytes and finishes it; [then] runs once [at] of them are written. */
    private suspend fun WebTransportSession.sendWhole(
        size: Int,
        at: Int = size,
        then: suspend () -> Unit = {},
    ) {
        val stream = openUni().getOrElse { fail("no stream: $it") }
        var left = size
        while (left > 0) {
            if (size - left == at) then()
            val now = minOf(left, 10_000)
            stream.write(5, Filler(now)).fold({ }, { error("$it") })
            left -= now
        }
        stream.closeWrite().fold({ }, { error("$it") })
    }

    private suspend fun WebTransportSession.hear(heard: Heard) {
        acceptUniEach { stream ->
            heard.end.complete(stream.readEach { heard.bytes += remaining.also { skip() } })
        }
        heard.sessionEnd.complete(awaitEnd())
    }

    private val narrow = options.withFlowControl(FlowControl.Default.withInitialMaxStreamDataUni(SMALL_WINDOW.bytes))

    private fun run(
        with: QuicClientOptions = options,
        served: suspend WebTransportSession.(Heard) -> Unit,
        client: suspend Both.() -> Unit,
    ) = VirtualPair.with(
        with.forHttp3Client(WebTransportTransport.On),
        oneWay = 60.milliseconds,
        serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
    ) { pair ->
        val here = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        val config =
            TransportConfig.Default
                .withClocks(pair.clocks())
                .withWorkers(Dispatchers.Unconfined)
                .withEndWork(here)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val quic = pair.client.connection.public()
        val heard = Heard()
        val made = CompletableDeferred<Http3Connection>()
        val serving =
            launch {
                server.serveHttp3(
                    config,
                    http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On()),
                    onWebTransport = { offer -> offer.accept { served(heard) } },
                    onRequest = { respond(h3Head(Status.NotFound)) },
                )
            }
        val clientRun =
            launch {
                quic.overHttp3(config, webTransport = WebTransportUse.On()) {
                    made.complete(this)
                    awaitCancellation()
                }
            }
        try {
            pair.runUntil(within = 30.seconds) { made.isCompleted }
            Both(pair, this, made.await(), quic, config, heard).client()
        } finally {
            clientRun.cancel()
            serving.cancel()
            endBoth(pair, quic, server)
        }
    }

    private suspend fun Both.session(block: suspend WebTransportSession.() -> Unit) =
        connectWebTransport(h3.webTransportEngine(), Url.Https("https://localhost/wt"), config = config) { block() }
            .fold({ }, { error("no session: $it") })

    @Test
    fun whatTheClientsBlockFinishedArrivesWholeBeforeTheSessionsEnd() {
        for (size in listOf(8, 20_000, 300_000)) {
            run(served = { hear(it) }) {
                val ended = scope.launch { session { sendWhole(size) } }
                pair.runUntil(within = 30.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
                assertEquals(size.toLong(), heard.bytes, "of $size")
                assertEquals<Failure>(End.PeerFinished, heard.end.await())
                assertIs<End.PeerClosed>(heard.sessionEnd.await())
            }
        }
    }

    @Test
    fun whatTheServersBlockFinishedArrivesWholeBeforeTheSessionsEnd() {
        for (size in listOf(8, 20_000, 300_000)) {
            run(served = { sendWhole(size) }) {
                val ended = scope.launch { session { hear(heard) } }
                pair.runUntil(within = 30.seconds) { ended.isCompleted }
                assertEquals(size.toLong(), heard.bytes, "of $size")
                assertEquals<Failure>(End.PeerFinished, heard.end.await())
                assertIs<End.PeerClosed>(heard.sessionEnd.await())
            }
        }
    }

    /** The first flight of the stream is lost: what the peer has is not whole until it was sent again, and the end waits for that. */
    @Test
    fun aLostStreamIsSentAgainBeforeTheSessionsEnd() =
        run(served = { hear(it) }) {
            val ready = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val ended =
                scope.launch {
                    session {
                        ready.complete(Unit)
                        go.await()
                        sendWhole(8_000)
                    }
                }
            pair.runUntil(within = 30.seconds) { ready.isCompleted }
            pair.runFor(1.seconds)
            pair.lose(PairEnd.Client, 5)
            go.complete(Unit)
            pair.runUntil(within = 30.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
            assertEquals(8_000L, heard.bytes)
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
        }

    @Test
    fun aLostStreamOfTheServersBlockIsSentAgainBeforeTheSessionsEnd() {
        val go = CompletableDeferred<Unit>()
        run(served = {
            go.await()
            sendWhole(8_000)
        }) {
            val ready = CompletableDeferred<Unit>()
            val ended =
                scope.launch {
                    session {
                        ready.complete(Unit)
                        hear(heard)
                    }
                }
            pair.runUntil(within = 30.seconds) { ready.isCompleted }
            pair.runFor(1.seconds)
            pair.lose(PairEnd.Server, 5)
            go.complete(Unit)
            pair.runUntil(within = 30.seconds) { ended.isCompleted }
            assertEquals(8_000L, heard.bytes)
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
            assertIs<End.PeerClosed>(heard.sessionEnd.await())
        }
    }

    /** The server loses one packet of a long transfer, halfway or near its end: its bytes go out again in a later one, and the close waits for those. */
    @Test
    fun aPacketLostInALongTransferIsSentAgainBeforeTheSessionsEnd() {
        val size = 1_000_000
        for (before in listOf(size / 2, size - 20_000)) {
            val loseTheNext = CompletableDeferred<() -> Unit>()
            run(served = { sendWhole(size, at = before) { loseTheNext.await()() } }) {
                loseTheNext.complete { pair.lose(PairEnd.Server, 1) }
                val ended = scope.launch { session { hear(heard) } }
                pair.runUntil(within = 60.seconds) { ended.isCompleted }
                assertEquals(size.toLong(), heard.bytes, "lost at $before")
                assertEquals<Failure>(End.PeerFinished, heard.end.await())
                assertIs<End.PeerClosed>(heard.sessionEnd.await())
            }
        }
    }

    /**
     * A peer that does not wait for our acknowledgement, as a browser may: streams with their finish and then the session's close, together. The server
     * can read the CONNECT stream before it has looked at what those streams are, and they are still the app's.
     */
    @Test
    fun streamsThatCameTogetherWithThePeersCloseAreTheApps() {
        for (streams in listOf(1, 3, 20)) {
            run(served = { heard ->
                acceptUniEach { arrival ->
                    val end = arrival.readEach { heard.bytes += remaining.also { skip() } }
                    if (end === End.PeerFinished) heard.finished++
                }
                heard.sessionEnd.complete(awaitEnd())
            }) {
                val ended =
                    scope.launch {
                        session {
                            val id = (this as Http3WebTransportSession).core.id
                            repeat(streams) {
                                val stream = quic.openUni().getOrElse { fail("no stream: $it") }
                                stream
                                    .write {
                                        (uniHeader(id.id) + List(8) { 7 }).forEach { writeByte(it.toByte()) }
                                    }.fold({ }, { error("$it") })
                                stream.closeWrite().fold({ }, { error("$it") })
                            }
                            // The peer's close at once: [WebTransportSession.close] would wait until the streams are acknowledged.
                            core.settle(SessionOver.weClosed(42u, "done")).let { }
                        }
                    }
                pair.runUntil(within = 30.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
                assertEquals(streams, heard.finished, "of $streams streams")
                assertEquals(8L * streams, heard.bytes, "of $streams streams")
                assertClosedWith42()
            }
        }
    }

    /** A stream of a session that is not there yet is held, and does not hold back the end of this one. */
    @Test
    fun aStreamHeldForAnotherSessionDoesNotDelayTheEnd() = theCloseIsHeardWithin(1.seconds, behind = uniHeader(4))

    /** A stream that stops inside its header may still be the session's: the end waits for it as long as for any stream's first bytes, no longer. */
    @Test
    fun aStreamThatStopsInsideItsHeaderDelaysTheEndByItsHeadWaitAtMost() =
        theCloseIsHeardWithin(PROTOCOL_WAIT + 1.seconds, behind = uniHeader(0).take(1))

    /** The peer's close is heard [within], with a stream before it of which only [behind] came. */
    private fun theCloseIsHeardWithin(
        within: Duration,
        behind: List<Int>,
    ) = run(served = { it.sessionEnd.complete(awaitEnd()).let { } }) {
        val closed = CompletableDeferred<Unit>()
        val ended =
            scope.launch {
                session {
                    val stream = quic.openUni().getOrElse { fail("no stream: $it") }
                    stream.write { behind.forEach { writeByte(it.toByte()) } }.fold({ }, { error("$it") })
                    (this as Http3WebTransportSession).core.settle(SessionOver.weClosed(42u, "done")).let { }
                    closed.complete(Unit)
                }
            }
        pair.runUntil(within = 30.seconds) { closed.isCompleted }
        pair.runUntil(within = within) { heard.sessionEnd.isCompleted }
        assertClosedWith42()
        pair.runUntil(within = 30.seconds) { ended.isCompleted }
    }

    /** What the peer finished before its close is the app's to read, also when it reads only long after the session ended. */
    @Test
    fun whatArrivedBeforeThePeersCloseIsReadAfterIt() =
        run(served = { sendWhole(8_000) }) {
            val url = Url.Https("https://localhost/wt")
            val owner = ConnectionScope(scope, config)
            val dialing = scope.async { owner.connectWebTransport(h3.webTransportEngine(), url) }
            pair.runUntil(within = 30.seconds) { dialing.isCompleted }
            val session = dialing.await().fold({ it }, { error("no session: $it") })
            val ended = scope.async { session.awaitEnd() }
            pair.runUntil(within = 30.seconds) { ended.isCompleted }
            pair.runFor(1.seconds)
            val reading = scope.launch { session.hear(heard) }
            pair.runUntil(within = 30.seconds) { reading.isCompleted }
            assertEquals(8_000L, heard.bytes)
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
        }

    /** The peer reads nothing, so its window holds the rest back: the end comes at the limit, and the connection's report names the session. */
    @Test
    fun aPeerThatNeverReadsEndsTheBlockAtTheLimitAndTheReportNamesTheSession() =
        run(narrow, served = { it.sessionEnd.complete(awaitEnd()) }) {
            val began = pair.now()
            val ended = scope.launch { session { this@run.sendQueued(this) } }
            pair.runUntil(within = 60.seconds) { ended.isCompleted }
            assertLimit(pair.now() - began)
            pair.runUntil(within = 30.seconds) { heard.sessionEnd.isCompleted }
            assertIs<End.PeerClosed>(heard.sessionEnd.await(), "the session still says goodbye")
            assertUnfinishedNamed()
        }

    /** The network is gone: no acknowledgement comes, and the block's end does not hang. */
    @Test
    fun aPeerThatNeverAcknowledgesEndsTheBlockAtTheLimit() =
        run(served = { hear(it) }) {
            val ready = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val ended =
                scope.launch {
                    session {
                        ready.complete(Unit)
                        go.await()
                        sendWhole(5_000)
                    }
                }
            pair.runUntil(within = 30.seconds) { ready.isCompleted }
            pair.lose(PairEnd.Client, Int.MAX_VALUE)
            val began = pair.now()
            go.complete(Unit)
            pair.runUntil(within = 60.seconds) { ended.isCompleted }
            assertLimit(pair.now() - began)
            assertUnfinishedNamed()
        }

    /** While a session ends in order, nothing new joins it: an open answers our own end. */
    @Test
    fun aSessionThatEndsInOrderOpensNoStream() =
        run(narrow, served = { it.sessionEnd.complete(awaitEnd()) }) {
            val held = CompletableDeferred<WebTransportSession>()
            val ended =
                scope.launch {
                    session {
                        held.complete(this)
                        this@run.sendQueued(this)
                    }
                }
            pair.runUntil(within = 30.seconds) { held.isCompleted }
            pair.runFor(2.seconds)
            assertTrue(!ended.isCompleted, "the end waits for the peer")
            val opening = scope.async { held.await().openUni() }
            pair.runUntil(within = 1.seconds) { opening.isCompleted }
            val refused = opening.await().fold({ fail("opened: $it") }, { it })
            assertTrue("WeClosed" in "$refused" || refused.toString().contains("Ended"), "$refused")
            pair.runUntil(within = 60.seconds) { ended.isCompleted }
        }

    /** A block that threw is cut at once: nothing waits for the peer. */
    @Test
    fun aBlockThatThrowsIsCutAtOnce() =
        run(narrow, served = { it.sessionEnd.complete(awaitEnd()) }) {
            val bug = IllegalStateException("the app failed")
            val ended =
                scope.async {
                    runCatching {
                        session {
                            this@run.sendQueued(this)
                            throw bug
                        }
                    }.exceptionOrNull()
                }
            val began = pair.now()
            pair.runUntil(within = 5.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
            assertTrue(pair.now() - began < 3_000_000_000L)
            assertEquals<Throwable?>(bug, ended.await())
            assertTrue(heard.sessionEnd.await() !is End.PeerClosed)
        }

    /** The app's own close delivers first too: the first flight is lost, and the peer has all of it, then the close with its code and reason. */
    @Test
    fun theAppsOwnCloseDeliversWhatWasFinishedAndThenSaysItsCode() =
        afterReady(served = { hear(it) }, then = { pair.lose(PairEnd.Client, 5) }, block = {
            sendWhole(8_000)
            assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(close(WebTransportAppErrorCode(42u), said("done"))).connections)
        }) { ended ->
            pair.runUntil(within = 30.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
            assertEquals(8_000L, heard.bytes)
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
            assertClosedWith42()
        }

    /** The caller of a close goes: the close goes on without it, and the code it was given is the session's, whatever ends the block then. */
    @Test
    fun aCloseWhoseCallerWasCancelledGoesOn() =
        afterReady(served = { hear(it) }, then = { pair.lose(PairEnd.Client, 5) }, block = {
            sendWhole(8_000)
            val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { close(WebTransportAppErrorCode(42u), said("done")).let { } }
            assertTrue(closing.isActive, "the close waits for the peer")
            closing.cancelAndJoin()
        }) { ended ->
            pair.runUntil(within = 30.seconds) { ended.isCompleted && heard.sessionEnd.isCompleted }
            assertEquals(8_000L, heard.bytes)
            assertEquals<Failure>(End.PeerFinished, heard.end.await())
            assertClosedWith42()
        }

    /** A close to a peer whose network is gone ends at the limit too. */
    @Test
    fun theAppsOwnCloseEndsAtTheLimit() =
        afterReady(served = { hear(it) }, then = { pair.lose(PairEnd.Client, Int.MAX_VALUE) }, block = {
            sendWhole(5_000)
            val left = assertIs<ShutdownReport.Incomplete>(close(WebTransportAppErrorCode(42u), said("done"))).unfinished.single()
            assertEquals(UnfinishedWhy.LimitReached, assertIs<WebTransportSessionCut>(left).why)
        }) { ended ->
            val began = pair.now()
            pair.runUntil(within = 60.seconds) { ended.isCompleted }
            assertLimit(pair.now() - began)
            assertUnfinishedNamed()
        }

    private suspend fun Both.assertClosedWith42() {
        val end = assertIs<End.PeerClosed>(heard.sessionEnd.await())
        assertEquals(42L, assertIs<WireCode>(end.code).wire)
        assertEquals("${PeerReason.of("done")}", "${end.reason}")
    }

    /** One session whose [block] begins once the connection is quiet and [then] has run. */
    private fun afterReady(
        served: suspend WebTransportSession.(Heard) -> Unit,
        then: Both.() -> Unit,
        block: suspend BlockOf.() -> Unit,
        check: suspend Both.(Job) -> Unit,
    ) = run(served = served) {
        val ready = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val both = this
        val ended =
            scope.launch {
                session {
                    ready.complete(Unit)
                    go.await()
                    BlockOf(this, both.scope).block()
                }
            }
        pair.runUntil(within = 30.seconds) { ready.isCompleted }
        pair.runFor(1.seconds)
        then()
        go.complete(Unit)
        check(ended)
    }

    private class BlockOf(
        session: WebTransportSession,
        val scope: CoroutineScope,
    ) : WebTransportSession by session

    /**
     * Finishes more than the window of a peer that does not read, and goes on without the answer: the rest, and the finish, wait in the stream's
     * queue. The app that left its finish so has asked for it, and the session's end waits for it as for one that was answered.
     */
    private suspend fun Both.sendQueued(session: WebTransportSession) {
        val stream = session.openUni().getOrElse { fail("no stream: $it") }
        repeat((SMALL_WINDOW + 30_000) / 5_000) { stream.queue(5, Filler(5_000)).fold({ }, { error("$it") }) }
        val finishing = scope.launch(start = CoroutineStart.UNDISPATCHED) { stream.closeWrite().fold({ }, { }) }
        pair.clocks().monotonic.run { sleepUntil(Nanos(now().raw + 1_000_000_000L)) }
        finishing.cancel()
    }

    private companion object {
        const val SMALL_WINDOW = 16_384
    }

    private fun assertLimit(took: Long) {
        val limit = Shutdown.DEFAULT_WITHIN
        assertTrue(took >= limit.inWholeNanoseconds, "it waited ${took / 1_000_000} ms")
        assertTrue(took < (limit + 2.seconds).inWholeNanoseconds, "it waited ${took / 1_000_000} ms")
    }

    private suspend fun Both.assertUnfinishedNamed() {
        val closing = scope.async { h3.close(Shutdown.Immediate) }
        pair.runUntil(within = 30.seconds) { closing.isCompleted }
        val report = assertIs<ShutdownReport.Incomplete>(closing.await())
        val left = report.unfinished.filterIsInstance<WebTransportUnfinished>().single()
        assertEquals(listOf(0L), left.sessions.map { it.id.connectStream.id })
    }
}
