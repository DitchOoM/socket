@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.server.HttpListener
import com.ditchoom.io.readEach
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.testkit.testConfig
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `stopAccepting()` lets the requests in flight finish, however long they take; the end of the owner has a limit of its own. A server and a
 * client on a [FakeNetwork], in virtual time.
 */
class Http2ServerStopAcceptingTest {
    /** A server whose one request takes [takes], which has begun, and what its client gets of it. */
    private class Begun(
        val owner: ConnectionScope,
        val server: HttpListener<Http2ServerExchange>,
        val answer: Deferred<Outcome<String, Failure>>,
        val serving: Job,
    )

    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    private suspend fun TestScope.begun(
        takes: Duration,
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
    ): Begun {
        val net = FakeNetwork(this)
        val config = net.config(TransportConfig.Default.leaked())
        val thread = StandardTestDispatcher(testScheduler)
        val owner = ConnectionScope(backgroundScope, config)
        val started = CompletableDeferred<Unit>()
        val bound = CompletableDeferred<HttpListener<Http2ServerExchange>>()
        val serving = CompletableDeferred<Job>()
        net.host("server.test") {
            serving.complete(
                launch {
                    val listener =
                        net
                            .bindTcp(
                                owner,
                                BindTo.anyAddress(Port(80)),
                                ServerTls.Plaintext,
                            ).fold({ it }, { fail("not bound: $it") })
                    val server =
                        ServedServer(
                            listener,
                            config,
                            Http2ServerOptions.Default.withDispatcher(thread),
                            OnThrow.Cut,
                            owner.group(config),
                        )
                    server.placed(owner, owner.admit(server) ?: fail("the owner had ended"))
                    bound.complete(server)
                    server.serve(group) {
                        started.complete(Unit)
                        delay(takes)
                        respond(ok, "done".toReadBuffer(factory = BufferFactory.managed()))
                    }
                },
            )
        }
        val server = bound.await()
        val client =
            ConnectionScope(backgroundScope, config)
                .connectHttp2(
                    net.transport(Dial("server.test", 80), ClientTls.Plaintext, config = config),
                    Origin.Http("server.test"),
                    Http2Options.Default.withDispatcher(thread),
                ).fold({ it }, { fail("no connection: $it") })
        val answer =
            async {
                client.send(RequestHead(Method.Get, RequestTarget("/slow"), HttpVersion.Http2, Fields.Empty)).fold(
                    { call ->
                        call.response().fold(
                            { response ->
                                val text = StringBuilder()
                                val end = response.body.readEach { text.append(readString()) }
                                response.close()
                                when (end) {
                                    End.PeerFinished -> Outcome.ok(text.toString())
                                    else -> Outcome.failed(end)
                                }
                            },
                            { Outcome.failed(it) },
                        )
                    },
                    { Outcome.failed(it) },
                )
            }
        started.await()
        return Begun(owner, server, answer, serving.await())
    }

    @Test
    fun aRequestThatTakesLongerThanAShutdownsLimitIsAnswered() =
        runTest {
            val run = begun(takes = 5.minutes)
            run.server.stopAccepting()
            assertEquals("done", run.answer.await().fold({ it }, { "cut: $it" }))
            assertEquals(5.minutes.inWholeMilliseconds, currentTime, "answered when it was ready")
        }

    @Test
    fun aCancelledServeStopsTheServerAndTheRequestInFlightIsAnswered() =
        runTest {
            val run = begun(takes = 5.minutes)
            run.serving.cancelAndJoin()
            assertEquals(0L, currentTime, "whoever cancelled it does not wait")
            assertEquals("done", run.answer.await().fold({ it }, { "cut: $it" }))
        }

    @Test
    fun aDrainEndsTheServersOwnConnectionsAndNotAnotherOwners() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            val own = begun(takes = 1.minutes)
            own.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds)).let { }
            assertTrue(own.answer.await().fold({ false }, { true }), "its request was cut at the limit")
            assertEquals(7_000L, currentTime)
            val other = begun(takes = 1.minutes, group = { others })
            assertEquals(ShutdownReport.Clean, other.server.drain(Duration.ZERO, Shutdown.Graceful(7.seconds)))
            assertEquals("done", other.answer.await().fold({ it }, { "cut: $it" }))
        }

    @Test
    fun aConnectionOfAnotherOwnerIsToldGoodbyeWhenTheServerStops() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            val run = begun(takes = 1.minutes, group = { others })
            run.server.stopAccepting()
            assertEquals("done", run.answer.await().fold({ it }, { "cut: $it" }))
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
            assertTrue(run.answer.await().fold({ false }, { true }), "what was left was cut")
        }
}
