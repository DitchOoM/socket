@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.http2Kind
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.testkit.testConfig
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The content of a whole answer, or what cut it, and [isOver]: whether the server ended the connection it came on. */
internal class Asked(
    val answer: Outcome<String, Failure>,
    val isOver: () -> Boolean,
)

/** Asks "/slow" of the server on [net], on a connection of [owner]. */
internal typealias Asks = suspend (net: FakeNetwork, owner: ConnectionScope, pump: CoroutineDispatcher) -> Asked

internal val askOverHttp1: Asks = { net, owner, _ ->
    val text = StringBuilder()
    net
        .connectTcp(owner, Dial("server.test", 80), ClientTls.Plaintext)
        .fold({ it }, { fail("no connection: $it") })
        .run {
            write { writeText("GET /slow HTTP/1.1\r\nHost: server.test\r\n\r\n") }.fold({ }, { fail("not written: $it") })
            val ends = ArrayList<Failure>()
            while (ends.isEmpty() && !text.endsWith("\r\n\r\ndone")) read { text.append(readString()) }.fold({ }, { ends += it })
            // As every HTTP/1.1 client does: the server waits for the client's end once it said that it closes (RFC 9112 section 9.6).
            val said = text.contains("connection: close", ignoreCase = true)
            if (said) abort()
            Asked(if (ends.isEmpty()) Outcome.ok("done") else Outcome.failed(ends.single())) { said || ends.isNotEmpty() }
        }
}

internal val askOverHttp2: Asks = { net, owner, pump ->
    val connection =
        owner
            .connectHttp2(
                net.transport(Dial("server.test", 80), ClientTls.Plaintext, config = owner.config),
                Origin.Http("server.test"),
                Http2Options.Default.withDispatcher(pump),
            ).fold({ it }, { fail("no connection: $it") })
    val answer =
        connection
            .send(RequestHead(Method.Get, RequestTarget("/slow"), HttpVersion.Http2, Fields.Empty))
            .fold(
                { call ->
                    call.response().fold(
                        { response ->
                            val text = StringBuilder()
                            val end = response.body.readEach { text.append(readString()) }
                            response.close()
                            if (end == End.PeerFinished) Outcome.ok(text.toString()) else Outcome.failed(end)
                        },
                        { Outcome.failed(it) },
                    )
                },
                { Outcome.failed(it) },
            )
    Asked(answer) { connection.core.leftItsOwner() }
}

/**
 * How a server ends, the same rows for every version and every bind: `stopAccepting` and a cancelled `serve` let the requests in flight finish,
 * however long they take; `drain` and the owner's end have a limit, and say what they cut at it; `group` picks whose a connection is; and the
 * handlers run on the config's workers. Servers and clients are on a [FakeNetwork], in virtual time. Each of [clients] has one request in flight.
 */
abstract class ServerEndRows internal constructor(
    private val kind: (TransportConfig, CoroutineDispatcher) -> ServerKind<ServerExchange>,
    private val clients: List<Asks>,
) {
    /** A server whose every request takes some time, one from each client begun, and what the clients get of them. */
    private class Begun(
        val owner: ConnectionScope,
        val server: HttpListener<*>,
        val answers: List<Deferred<Asked>>,
        val serving: Job,
        /** Whose the clients' connections are. */
        val asking: ConnectionScope,
        /** Where the handlers ran. */
        val ranOn: List<ContinuationInterceptor?>,
        /** One more request from each client, on a connection of its own, which takes this long. */
        val again: suspend (takes: Duration) -> List<Deferred<Asked>>,
    ) {
        suspend fun answered(of: List<Deferred<Asked>> = answers) =
            of.forEach { asked -> assertEquals("done", asked.await().answer.fold({ it }, { "cut: $it" })) }

        suspend fun cut(why: String) = answers.forEach { asked -> assertTrue(asked.await().answer.fold({ false }, { true }), why) }
    }

    private suspend fun TestScope.begun(
        takes: Duration,
        goesOn: Duration = Duration.ZERO,
        config: (TransportConfig) -> TransportConfig = { it },
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
    ): Begun {
        val net = FakeNetwork(this)
        val told = config(net.config(TransportConfig.Default.leaked()))
        val thread = StandardTestDispatcher(testScheduler)
        val owner = ConnectionScope(backgroundScope, told)
        val started = Channel<Unit>(Channel.UNLIMITED)
        var lasts = takes
        val ranOn = ArrayList<ContinuationInterceptor?>()
        val bound = CompletableDeferred<HttpListener<ServerExchange>>()
        val serving = CompletableDeferred<Job>()
        net.host("server.test") {
            serving.complete(
                launch {
                    val listener =
                        net
                            .bindTcp(owner, BindTo.anyAddress(Port(80)), ServerTls.Plaintext)
                            .fold({ it }, { fail("not bound: $it") })
                    val server = owner.serverOn(listener, kind(told, thread), told, OnThrow.Cut).fold({ it }, { fail("not bound: $it") })
                    bound.complete(server)
                    server.serve(group) {
                        ranOn += currentCoroutineContext()[ContinuationInterceptor]
                        val mine = lasts
                        started.trySend(Unit).let { }
                        delay(mine)
                        respond(Status.Ok, "done".toReadBuffer(factory = BufferFactory.managed())).also { delay(goesOn) }
                    }
                },
            )
        }
        val server = bound.await()
        val asking = ConnectionScope(backgroundScope, told)
        val ask: suspend (Duration) -> List<Deferred<Asked>> = { duration ->
            lasts = duration
            clients.map { ask -> async { ask(net, asking, thread) } }.also { asked -> asked.forEach { _ -> started.receive() } }
        }
        return Begun(owner, server, ask(takes), serving.await(), asking, ranOn, ask)
    }

    @Test
    fun aRequestThatTakesLongerThanAShutdownsLimitIsAnswered() =
        runTest {
            val run = begun(takes = 5.minutes)
            run.server.stopAccepting()
            run.answered()
            assertEquals(5.minutes.inWholeMilliseconds, currentTime, "answered when it was ready")
        }

    @Test
    fun aCancelledServeStopsTheServerAndTheRequestInFlightIsAnswered() =
        runTest {
            val run = begun(takes = 5.minutes)
            run.serving.cancelAndJoin()
            assertEquals(0L, currentTime, "whoever cancelled it does not wait")
            run.answered()
        }

    @Test
    fun aDrainEndsTheServersOwnConnectionsAndNotAnotherOwners() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            val own = begun(takes = 1.minutes)
            own.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds)).let { }
            own.cut("its request was cut at the limit")
            assertEquals(7_000L, currentTime)
            val other = begun(takes = 1.minutes, group = { others })
            assertEquals(ShutdownReport.Clean.Confirmed, other.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds)))
            other.answered()
        }

    /** What `group` gave to another owner is that owner's to end: the drain says goodbye to it at once, cuts nothing of it, and has nothing of it in the report. */
    @Test
    fun aDrainSaysGoodbyeAtOnceToWhatAnotherOwnerHoldsAndReportsItsOwnAlone() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            var elsewhere = false
            val run = begun(takes = 1.minutes, group = { if (elsewhere) others else it.owner })
            elsewhere = true
            val inTime = run.again(5.seconds)
            val late = run.again(30.seconds)
            val drain = async { run.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds)) }
            run.answered(inTime)
            testScheduler.runCurrent()
            assertEquals(5_000L, currentTime)
            assertFalse(drain.isCompleted, "its own requests still run")
            inTime.forEach { assertTrue(it.await().isOver(), "it was told goodbye before its answer, not after the drain") }
            val left = assertIs<ShutdownReport.Incomplete>(drain.await()).unfinished
            assertEquals(7_000L, currentTime)
            assertEquals(clients.size, left.size, "one connection of its own for each client")
            run.cut("its own requests were cut at the limit")
            run.answered(late)
            testScheduler.runCurrent()
            assertEquals(30_000L, currentTime)
            late.forEach { assertTrue(it.await().isOver(), "its goodbye ended it with its last answer") }
        }

    @Test
    fun aDrainWhoseRequestsEndInTimeIsClean() =
        runTest {
            val run = begun(takes = 5.seconds)
            // Its answers were written and nobody here saw them arrive: one connection for each client says HandedOver, never Confirmed.
            assertEquals(
                clients.size,
                assertIs<ShutdownReport.Clean.HandedOver>(run.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds))).connections,
            )
            assertEquals(5_000L, currentTime, "it ends with the last answer")
            run.answered()
        }

    /** A request is unfinished until its answer is written whole; what its handler does after that is nobody's to wait for past the limit. */
    @Test
    fun aHandlerThatGoesOnAfterItsAnswerLeavesNothingUnfinished() =
        runTest {
            val run = begun(takes = 1.seconds, goesOn = 1.minutes)
            run.answered()
            // Its answers were written and nobody here saw them arrive: one connection for each client says HandedOver, never Confirmed.
            assertEquals(
                clients.size,
                assertIs<ShutdownReport.Clean.HandedOver>(run.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds))).connections,
            )
        }

    /** The limit of the owner's end is the connection's own limit too, and both pass in the same step: what was cut there is in the report. */
    @Test
    fun anEndThatCutARequestAtItsLimitSaysSo() =
        runTest {
            val limit = Shutdown.Graceful(7.seconds)
            val ends =
                listOf<Pair<String, suspend (Begun) -> ShutdownReport>>(
                    "drain" to { it.server.drain(Duration.ZERO, limit) },
                    "shutdown" to { it.owner.shutdown(limit) },
                )
            for ((name, end) in ends) {
                val run = begun(takes = 1.minutes)
                val report = end(run)
                run.cut("$name: its request was cut at the limit")
                val left = assertIs<ShutdownReport.Incomplete>(report, name).unfinished
                assertEquals(clients.size, left.size, name)
                for (one in left) {
                    assertEquals(UnfinishedWhy.LimitReached, one.why, name)
                    assertEquals(1, assertIs<HttpUnfinished>(one).requests.size, name)
                }
            }
        }

    /** An HTTP/2 client's connection has an owner as a server's has, and its end says what it cut in the same words. */
    protected fun aClientsEndSaysWhatItCut() =
        runTest {
            val run = begun(takes = 1.minutes)
            val left = assertIs<ShutdownReport.Incomplete>(run.asking.shutdown(Shutdown.Graceful(7.seconds))).unfinished.single()
            run.cut("its request was cut at the limit")
            assertEquals(UnfinishedWhy.LimitReached, assertIs<HttpUnfinished>(left).why)
        }

    @Test
    fun aConnectionOfAnotherOwnerIsToldGoodbyeWhenTheServerStops() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            val run = begun(takes = 1.minutes, group = { others })
            run.server.stopAccepting()
            run.answered()
            // The goodbye is what ends it: with its last request answered, nothing is left to wait for.
            run.serving.join()
            assertEquals(1.minutes.inWholeMilliseconds, currentTime)
        }

    @Test
    fun theOwnersEndKeepsItsOwnLimitAfterIt() =
        runTest {
            val run = begun(takes = 5.minutes)
            run.server.stopAccepting()
            delay(30.seconds)
            val asked = currentTime
            run.owner.shutdown(Shutdown.Graceful(7.seconds)).let { }
            assertEquals(7_000L, currentTime - asked, "the owner waits as long as it says and no longer")
            run.cut("what was left was cut")
        }

    @Test
    fun handlersRunOnTheConfigsWorkers() =
        runTest {
            val workers = StandardTestDispatcher(testScheduler)
            val run = begun(takes = 1.seconds, config = { it.withWorkers(workers) })
            run.answered()
            assertEquals(clients.size, run.ranOn.size)
            run.ranOn.forEach { assertSame<Any?>(workers, it) }
        }
}

/** [ServerEndRows] of `bindHttp2`. */
class Http2ServerEndTest :
    ServerEndRows({
        config,
        pump,
        ->
        http2Kind(config, HttpServerOptions.Default.withDispatcher(pump))
    }, listOf(askOverHttp2)) {
    @Test
    fun aClientsEndThatCutARequestAtItsLimitSaysSo() = aClientsEndSaysWhatItCut()
}

private val both: (TransportConfig, CoroutineDispatcher) -> ServerKind<ServerExchange> =
    { config, pump -> httpKind(config, HttpServerOptions.Default.withDispatcher(pump)) }

/** [ServerEndRows] of `bindHttp`, with an HTTP/1.1 client. */
class BindHttpEndByHttp1Test : ServerEndRows(both, listOf(askOverHttp1))

/** [ServerEndRows] of `bindHttp`, with an HTTP/2 client. */
class BindHttpEndByHttp2Test : ServerEndRows(both, listOf(askOverHttp2))

/** [ServerEndRows] of `bindHttp`, with a client of each version at once. */
class BindHttpEndByBothTest : ServerEndRows(both, listOf(askOverHttp1, askOverHttp2))
