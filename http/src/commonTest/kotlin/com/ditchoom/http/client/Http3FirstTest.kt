@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Method
import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Scheme
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.TlsNotPossible
import com.ditchoom.http.Url
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpAnswered
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.pipebuf.CountedMemory
import com.ditchoom.io.HoldsNothing
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Replaying
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `Versions.Http3First`: QUIC alone for its head start, then TCP beside it, and the first that is up carries the calls. HTTP/3 is a scripted
 * connector here whose connections speak through a link the test plays, so each order is forced on the test's clock.
 */
class Http3FirstTest {
    @OptIn(ProtocolAuthor::class)
    private object NoAnswer : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    @OptIn(ProtocolAuthor::class)
    private object TcpRefused : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    /** A connector that dials when the test says so; its connections are links to [QUIC]. */
    private class Quic(
        private val rig: () -> ClientRig,
    ) : ClientConnector {
        /** The dials under way or over, oldest first: complete one to answer it. */
        val dials = ArrayList<CompletableDeferred<Outcome<Unit, Failure>>>()
        var givenUp = 0

        /** A dial that was given up is over when this is. */
        var dying: CompletableDeferred<Unit> = CompletableDeferred(Unit)
        private val scope = CoroutineScope(SupervisorJob())

        override val version: HttpVersion get() = HttpVersion.Http3

        override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> {
            val dial = CompletableDeferred<Outcome<Unit, Failure>>()
            dials.add(dial)
            val answer =
                try {
                    dial.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    givenUp++
                    withContext(NonCancellable) { dying.await() }
                    throw e
                }
            answer.fold({}, { return Outcome.failed(RequestNotSent.Intercepted(it)) })
            val made =
                Http2Shared(rig().net(QUIC), H2Settings.Default, Scheme.Https, Replaying.Off, HttpWatch.Off, FieldHiding.Off, 10.seconds) {}
            made.open(scope, Dispatchers.Unconfined, HoldsNothing).let { }
            return Outcome.ok(OfHttp3(made))
        }

        fun up() = dials.last().complete(Outcome.Ok).let { }

        fun fails(why: Failure) = dials.last().complete(Outcome.failed(why)).let { }
    }

    /** An HTTP/2 machine under the name of HTTP/3. */
    private class OfHttp3(
        made: ClientConnection,
    ) : ClientConnection by made {
        override val version: HttpVersion get() = HttpVersion.Http3
    }

    private class Rig(
        memory: BufferFactory = BufferFactory.managed(),
        settings: (HttpSettings) -> HttpSettings = { it },
    ) {
        lateinit var rig: ClientRig
        val quic = Quic { rig }

        init {
            rig = ClientRig(memory = memory) { settings(it.withConnector(quic).withVersions(Versions.Http3First)) }
        }
    }

    private val url = "https://a.test/x"

    private fun once(): ReadBuffer =
        BufferFactory
            .managed()
            .allocate(4.bytes)
            .also { it.writeInt(1) }
            .also { it.resetForRead() }

    private fun TestScope.answers(
        rig: ClientRig,
        origin: Origin,
        status: Int,
    ) = peer(rig, origin).also {
        it.head(1, status, end = true)
        runCurrent()
    }

    private fun HttpResult<*>.status(): Int = assertIs<HttpResult.Success<*>>(this, "$this").status.code

    @Test
    fun quicThatIsUpWithinItsHeadStartIsUsedAndTcpNeverDials() =
        runTest {
            val r = Rig()
            val calls = List(3) { async { r.rig.http.get(url, Bodies.Discard) } }
            runCurrent()
            assertEquals(1, r.quic.dials.size, "the calls share one race")
            pass(r.rig, 249.milliseconds)
            r.quic.up()
            runCurrent()
            val peer = peer(r.rig, QUIC)
            for (stream in listOf(1, 3, 5)) peer.head(stream, 201, end = true)
            runCurrent()
            for (call in calls) assertEquals(201, call.await().status())
            assertTrue(r.rig.offers.isEmpty())
            r.rig.cut()
        }

    @Test
    fun aNetworkThatDropsUdpCostsTheHeadStartOnceAndThenNothing() =
        runTest {
            val r = Rig()
            val first = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            assertTrue(r.rig.offers.isEmpty())
            pass(r.rig, 250.milliseconds)
            assertEquals(1, r.rig.offers.size, "TCP dials beside it")
            val tcp = answers(r.rig, A, 200)
            assertEquals(200, first.await().status())
            assertEquals(1, r.quic.givenUp, "the other dial is given up")
            val second = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            tcp.head(3, 204, end = true)
            runCurrent()
            assertEquals(204, second.await().status())
            assertEquals(1, r.quic.dials.size, "and is not asked again now")
            r.rig.cut()
        }

    @Test
    fun whatWasLearnedOutlivesTheOriginsConnectionsAndIsAskedAgainLaterAndLater() =
        runTest {
            val r = Rig()
            // Each round: the call that finds HTTP/3 worth a try loses the head start, the calls before that do not.
            for ((round, pause) in listOf(1.minutes, 2.minutes, 4.minutes).withIndex()) {
                val asks = async { r.rig.http.get(url, Bodies.Discard) }
                runCurrent()
                assertEquals(round + 1, r.quic.dials.size)
                pass(r.rig, 250.milliseconds)
                answers(r.rig, A, 200)
                asks.await().status()
                r.rig
                    .net(A)
                    .link
                    .lose()
                runCurrent()
                assertEquals(
                    0,
                    r.rig.http.core.sites
                        .count(),
                    "no connection is left",
                )
                pass(r.rig, pause - 1.seconds)
                val tooEarly = async { r.rig.http.get(url, Bodies.Discard) }
                runCurrent()
                assertEquals(round + 1, r.quic.dials.size)
                answers(r.rig, A, 200)
                tooEarly.await().status()
                r.rig
                    .net(A)
                    .link
                    .lose()
                pass(r.rig, 1.seconds)
            }
            // It works at last: the origin is asked over HTTP/3 again, and at once.
            val works = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            r.quic.up()
            runCurrent()
            answers(r.rig, QUIC, 201)
            assertEquals(201, works.await().status())
            r.rig.cut()
        }

    @Test
    fun quicThatFailsAtOnceDoesNotHoldTcpBack() =
        runTest {
            val r = Rig()
            val call = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            r.quic.fails(NoAnswer)
            runCurrent()
            assertEquals(1, r.rig.offers.size, "no time has passed")
            answers(r.rig, A, 200)
            assertEquals(200, call.await().status())
            r.rig.cut()
        }

    @Test
    fun aPostAnsweredOverTcpAfterQuicFailedHasItsAnswerAndIsNeverCalledNotSent() =
        runTest {
            for (status in listOf(200, 500)) {
                val r = Rig()
                val call = async { r.rig.http.post(url, HttpContent.of(Bodies.OctetStream, once()), Bodies.Discard) }
                runCurrent()
                r.quic.fails(NoAnswer)
                runCurrent()
                answers(r.rig, A, status)
                val answer = call.await()
                assertEquals(status, (answer as? HttpAnswered)?.status?.code, "$answer")
                r.rig.cut()
            }
        }

    @Test
    fun quicThatIsSlowButFirstWinsAndTheTcpDialIsGivenUp() =
        runTest {
            val r = Rig()
            r.rig.held = CompletableDeferred()
            val call = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 300.milliseconds)
            assertEquals(1, r.rig.offers.size)
            r.quic.up()
            runCurrent()
            answers(r.rig, QUIC, 201)
            assertEquals(201, call.await().status())
            r.rig.held.complete(Unit)
            runCurrent()
            assertEquals(0, r.rig.net(A).dials, "the handshake that was given up opened nothing")
            r.rig.cut()
        }

    /** RFC 9114 section 8.1: "the requested operation cannot be served over HTTP/3. The peer should retry over HTTP/1.1." */
    @Test
    fun aServerThatWantsHttp11SaidOverHttp3IsAskedOverHttp11FromThenOn() =
        runTest {
            val r = Rig()
            val call = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            r.quic.up()
            runCurrent()
            peer(r.rig, QUIC).rst(1, VERSION_FALLBACK)
            runCurrent()
            val link = r.rig.link(A)
            runCurrent()
            link.flush()
            assertTrue(link.written().startsWith("GET /x HTTP/1.1\r\n"), "the request is said again, in HTTP/1.1")
            link.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
            runCurrent()
            assertEquals(200, call.await().status())
            val next = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            link.feed("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n")
            runCurrent()
            assertEquals(201, next.await().status())
            assertEquals(1, r.quic.dials.size, "QUIC is not dialled again to hear the same")
            r.rig.cut()
        }

    @Test
    fun aCallThatMayUseOnlyHttp3IsNotSentOverHttp11() =
        runTest {
            val r = Rig()
            val only = HttpRequest.of(com.ditchoom.http.Method.Get, url).withVersions(Versions.Only(HttpVersion.Http3))
            val call = async { r.rig.http.send(only, Bodies.Discard) }
            runCurrent()
            r.quic.up()
            runCurrent()
            peer(r.rig, QUIC).rst(1, VERSION_FALLBACK)
            runCurrent()
            assertIs<HttpResult.NoResponse>(call.await())
            assertEquals(0, r.rig.offers.size)
            r.rig.cut()
        }

    @Test
    fun aCallThatWaitsForTheSameTcpDialKeepsItWhenQuicWins() =
        runTest {
            val r = Rig()
            r.rig.held = CompletableDeferred()
            val auto = HttpRequest.of(com.ditchoom.http.Method.Get, url).withVersions(Versions.Auto)
            val overTcp = async { r.rig.http.send(auto, Bodies.Discard) }
            val first = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 300.milliseconds)
            r.quic.up()
            runCurrent()
            answers(r.rig, QUIC, 201)
            assertEquals(201, first.await().status())
            r.rig.held.complete(Unit)
            runCurrent()
            answers(r.rig, A, 200)
            assertEquals(200, overTcp.await().status())
            r.rig.cut()
        }

    @Test
    fun aCallThatComesWhileALostDialIsStillEndingGetsADialOfItsOwn() =
        runTest {
            val r = Rig()
            r.quic.dying = CompletableDeferred()
            val first = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 250.milliseconds)
            answers(r.rig, A, 200)
            assertEquals(1, r.quic.givenUp)
            val only = HttpRequest.of(com.ditchoom.http.Method.Get, url).withVersions(Versions.Only(HttpVersion.Http3))
            val insists = async { r.rig.http.send(only, Bodies.Discard) }
            runCurrent()
            assertTrue(insists.isActive, "the end of another call's dial is not this call's")
            r.quic.dying.complete(Unit)
            runCurrent()
            assertEquals(200, first.await().status())
            assertEquals(2, r.quic.dials.size)
            r.quic.up()
            runCurrent()
            answers(r.rig, QUIC, 201)
            assertEquals(201, insists.await().status())
            r.rig.cut()
        }

    @Test
    fun tcpThatFailsLeavesTheCallToQuicAndWhenBothFailTheCallIsNotSent() =
        runTest {
            val r = Rig()
            r.rig.servers[A] = Server.Refuses(TcpRefused)
            val saved = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 250.milliseconds)
            assertTrue(saved.isActive, "QUIC still dials")
            r.quic.up()
            runCurrent()
            answers(r.rig, QUIC, 201)
            assertEquals(201, saved.await().status())
            r.rig
                .net(QUIC)
                .link
                .lose()
            runCurrent()

            val lost = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            r.quic.fails(NoAnswer)
            runCurrent()
            val neither = assertIs<NeitherConnected>(assertIs<HttpResult.NotSent>(lost.await()).why)
            assertEquals(NoAnswer, assertIs<RequestNotSent.Intercepted>(neither.http3).why)
            assertEquals(TcpRefused, assertIs<RequestNotSent.Intercepted>(neither.tcp).why)
            r.rig.cut()
        }

    @Test
    fun aClientThatEndsDuringTheRaceSendsNothingAndLeavesNoDial() =
        runTest {
            val r = Rig()
            r.rig.held = CompletableDeferred()
            val call = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 300.milliseconds)
            val ending = async { r.rig.http.shutdown(Shutdown.Immediate) }
            runCurrent()
            assertIs<HttpResult.NotSent>(call.await())
            ending.await().let { }
            assertEquals(1, r.quic.givenUp)
        }

    /**
     * A call that leaves during the race has no connection, on either side of it, that could give back what it holds: it does itself.
     * While QUIC dials alone, then while TCP dials beside it; the race goes on for the next call, and the client's end leaves nothing.
     */
    @Test
    fun aCallCancelledDuringTheRaceGivesBackWhatItHeld() =
        runTest {
            val counted = CountedMemory()
            val r = Rig(counted)
            r.rig.held = CompletableDeferred()
            val held = ArrayList<Int>()
            repeat(4) { round ->
                val call = async { r.rig.http.get(url, Bodies.Discard) }
                runCurrent()
                // From the third round on the head start is over, and TCP dials beside QUIC.
                if (round == 2) pass(r.rig, 300.milliseconds)
                call.cancel()
                runCurrent()
                held.add(counted.outstanding)
            }
            assertEquals(List(4) { held[0] }, held)
            r.rig.http
                .shutdown(Shutdown.Immediate)
                .let { }
            runCurrent()
            assertEquals(0, counted.outstanding)
            assertEquals(0, counted.doubleFrees)
        }

    private companion object {
        const val VERSION_FALLBACK = 0x0110

        /** Where the scripted HTTP/3 connections are played. */
        val QUIC = Origin.Https("quic.test")
    }

    /** An origin whose server only HTTP/3 can check as the settings say: TCP is never dialled for it, whatever a call asks and however QUIC ends. */
    @Test
    fun anOriginOfAnHttp3CheckIsNeverReachedOverTcp() =
        runTest {
            for (versions in listOf(Versions.Auto, Versions.Only(HttpVersion.Http11), Versions.Only(HttpVersion.Http2))) {
                val r = Rig { it.withTls(A, OriginTls.Http3Alone(object : OwnCheck {})) }
                val call = HttpRequest.of(Method.Get, Url.Https(A)).withVersions(versions)
                val why = assertIs<HttpResult.NotSent>(r.rig.http.send(call, Bodies.Discard)).why
                assertEquals(TlsDemand.Http3Check, assertIs<TlsNotPossible>(why).asked, "$versions")
                assertTrue(r.rig.offers.isEmpty() && r.quic.dials.isEmpty())
                r.rig.cut()
            }
            val r = Rig { it.withTls(A, OriginTls.Http3Alone(object : OwnCheck {})) }
            // QUIC fails, and is asked again by the next call: TCP was never up, so nothing was learned against it.
            repeat(2) { round ->
                val fails = async { r.rig.http.get(url, Bodies.Discard) }
                runCurrent()
                assertEquals(round + 1, r.quic.dials.size)
                pass(r.rig, 250.milliseconds)
                r.quic.fails(TcpRefused)
                runCurrent()
                val neither = assertIs<NeitherConnected>(assertIs<HttpResult.NotSent>(fails.await()).why)
                assertEquals<Failure>(TcpRefused, assertIs<RequestNotSent.Intercepted>(neither.http3).why)
                assertEquals(TlsDemand.Http3Check, assertIs<TlsNotPossible>(neither.tcp).asked)
            }
            // QUIC later than its head start still wins: there is nothing beside it.
            val late = async { r.rig.http.get(url, Bodies.Discard) }
            runCurrent()
            pass(r.rig, 5.seconds)
            r.quic.up()
            runCurrent()
            peer(r.rig, QUIC).head(1, 201, end = true)
            runCurrent()
            assertEquals(201, late.await().status())
            assertTrue(r.rig.offers.isEmpty(), "TCP was dialled")
            r.rig.cut()
        }

    /** The last word on an origin's TLS is the only one, whichever version it was about. */
    @Test
    fun theLastWordOnAnOriginsTlsIsTheOnlyOne() {
        val own = OriginTls.Http3Alone(object : OwnCheck {})
        val settings = HttpSettings.Default
        assertIs<OriginTls.Config>(
            settings
                .withTls(A, own)
                .withTls(A, TlsConfig.Default)
                .tls
                .of(A),
        )
        assertIs<OriginTls.Http3Alone>(
            settings
                .withTls(A, TlsConfig.Default)
                .withTls(A, own)
                .tls
                .of(A),
        )
        assertIs<OriginTls.Http3Alone>(
            settings
                .withTls(own)
                .withTls(A, own)
                .withTls(TlsConfig.Default)
                .tls
                .of(A),
        )
        assertIs<OriginTls.Config>(
            settings
                .withTls(A, TlsConfig.Default)
                .withTls(own)
                .tls
                .of(A),
        )
    }
}
