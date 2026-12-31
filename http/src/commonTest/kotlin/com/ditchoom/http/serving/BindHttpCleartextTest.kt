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
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h2.Http2ClientPreface
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.testkit.testConfig
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What `bindHttp` makes of the first bytes of a connection in clear text, and of a connection that sends none. In virtual time, on a [FakeNetwork]. */
class BindHttpCleartextTest {
    private class Bound(
        val net: FakeNetwork,
        val owner: ConnectionScope,
        val server: HttpListener<ServerExchange>,
    )

    private suspend fun TestScope.bound(
        settings: H1ServerSettings = H1ServerSettings.Default,
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
    ): Bound {
        val net = FakeNetwork(this)
        val config = net.config(TransportConfig.Default.leaked())
        val options = HttpServerOptions.Default.withDispatcher(StandardTestDispatcher(testScheduler)).withHttp1(settings)
        val owner = ConnectionScope(backgroundScope, config)
        val bound = CompletableDeferred<HttpListener<ServerExchange>>()
        net.host("server.test") {
            launch {
                val listener = net.bindTcp(owner, BindTo.anyAddress(Port(80)), ServerTls.Plaintext).fold({ it }, { fail("not bound: $it") })
                val server =
                    owner
                        .serverOn(
                            listener,
                            httpKind(config, options),
                            config,
                            OnThrow.Cut,
                        ).fold({ it }, { fail("not bound: $it") })
                bound.complete(server)
                server.serve(group) {
                    val version = request.head.version
                    respond(Status.Ok, Fields.Empty) { write { writeText("over $version") }.fold({}, { fail("$it") }) }
                }
            }
        }
        return Bound(net, owner, bound.await())
    }

    /** One client's connection, and when and how the server ended it. */
    private suspend fun <R> Bound.client(block: suspend TcpConnection.() -> R): R =
        net.connectTcp(Dial("server.test", 80), ClientTls.Plaintext) { block() }.fold({ it }, { fail("no connection: $it") })

    private suspend fun TcpConnection.say(text: String) = write { writeText(text) }.fold({}, { fail("not written: $it") })

    private suspend fun TcpConnection.heard(until: String): String {
        val text = StringBuilder()
        while (until !in text) read { text.append(readString()) }.fold({}, { fail("$it after $text") })
        return text.toString()
    }

    private suspend fun TcpConnection.end(): Failure = readEach { fail("it said something: ${readString()}") }

    /** The first byte that is not the preface's decides: the client of a method that begins as the preface does gets its answer when its head is there. */
    @Test
    fun anHttp1ClientIsAnsweredWithoutAWaitHoweverItsHeadBegins() =
        runTest {
            val bound = bound()
            for (method in listOf("GET", "POST", "PUT", "PRI", "PROPFIND")) {
                bound.client {
                    say("$method / HTTP/1.1\r\nHost: h\r\nContent-Length: 0\r\n\r\n")
                    assertTrue("over HTTP/1.1" in heard("\r\n0\r\n\r\n"), method)
                }
            }
            assertEquals(0L, currentTime)
        }

    @Test
    fun aHeadThatComesByteByByteIsReadFromItsFirstByte() =
        runTest {
            bound().client {
                for (c in "PUT / HTTP/1.1\r\nHost: h\r\nContent-Length: 0\r\n\r\n") {
                    say(c.toString())
                    delay(1.milliseconds)
                }
                assertTrue("over HTTP/1.1" in heard("\r\n0\r\n\r\n"))
            }
        }

    /** The server's SETTINGS answer the last byte of the preface and none before it. */
    @Test
    fun thePrefaceByteByByteIsHttp2() =
        runTest {
            bound().client {
                val answer = async { read { currentTime to remaining }.fold({ it }, { fail("$it") }) }
                for (c in Http2ClientPreface) {
                    delay(1.milliseconds)
                    say(c.toString())
                }
                val (at, size) = answer.await()
                assertEquals(Http2ClientPreface.length.toLong(), at)
                assertTrue(size >= FRAME_HEADER, "a frame")
            }
        }

    /** Other bytes than the preface's are HTTP/1.1's to refuse, also when the client ends inside it. */
    @Test
    fun whatIsNeitherIsAnsweredByHttp1() =
        runTest {
            val bound = bound()
            for (text in listOf("\u0016\u0003\u0001 a TLS client\r\n\r\n", "PRI * HTTP/2.0\r\n\r\nSX")) {
                bound.client {
                    say(text)
                    assertTrue(heard("\r\n").startsWith("HTTP/1.1 "), text)
                }
            }
            bound.client {
                say("PRI * HT")
                closeWrite().fold({}, { fail("$it") })
                readEach { skip() }.let { assertEquals(0L, currentTime, "$it") }
            }
        }

    @Test
    fun aSilentClientIsClosedAfterTheIdleWait() =
        runTest {
            bound(H1ServerSettings.Default.withIdleWait(Deadline.Within(20.seconds))).client {
                assertEquals(End.PeerFinished, end())
                assertEquals(20_000L, currentTime)
            }
        }

    /** Nothing of a client that never spoke stays on its owner. A drain spreads the ends of what is there: with nothing there it takes no time. */
    @Test
    fun aClientThatNeverSpokeLeavesNoPlaceBehind() =
        runTest {
            val bound = bound()
            repeat(3) { bound.client { end() } }
            val asked = currentTime
            assertEquals(ShutdownReport.Clean, bound.server.drain(60.seconds, Shutdown.Graceful(7.seconds)))
            assertEquals(asked, currentTime)
        }

    /** One wait for the whole preface: a byte now and then does not begin it anew. */
    @Test
    fun aPrefaceThatNeverEndsIsClosedAfterTheHeadWait() =
        runTest {
            bound(H1ServerSettings.Default.withHeadWait(Deadline.Within(10.seconds))).client {
                delay(5.seconds)
                val ended = async { end() to currentTime }
                for (c in "PRI * HTTP") {
                    if (ended.isCompleted) break
                    write { writeText(c.toString()) }.fold({}, {})
                    delay(3.seconds)
                }
                assertEquals(15_000L, ended.await().second)
            }
        }

    /** A client that has said nothing, or not enough, has no request: every end of its server or its owner closes it at once and leaves nothing. */
    @Test
    fun aClientWhoseVersionIsNotKnownIsClosedByEveryEndAtOnce() =
        runTest {
            val others = ConnectionScope(backgroundScope, testConfig())
            val limit = Shutdown.Graceful(7.seconds)
            val ends =
                listOf<Pair<String, suspend (Bound) -> ShutdownReport>>(
                    "stopAccepting" to {
                        it.server.stopAccepting()
                        ShutdownReport.Clean
                    },
                    "drain" to { it.server.drain(Duration.ZERO, limit) },
                    "shutdown" to { it.owner.shutdown(limit) },
                    "shutdown at once" to { it.owner.shutdown(Shutdown.Immediate) },
                    "the end of its own owner" to { others.shutdown(limit) },
                )
            for ((name, end) in ends) {
                for (said in listOf("", "PRI")) {
                    if (name == "the end of its own owner" && said.isNotEmpty()) continue
                    val arrived = CompletableDeferred<Unit>()
                    val bound =
                        bound {
                            arrived.complete(Unit)
                            if (name == "the end of its own owner") others else it.owner
                        }
                    bound.client {
                        if (said.isNotEmpty()) say(said)
                        arrived.await()
                        testScheduler.runCurrent()
                        assertEquals(ShutdownReport.Clean, end(bound), name)
                        end()
                    }
                    assertEquals(0L, currentTime, "$name after '$said'")
                }
            }
        }

    private companion object {
        const val FRAME_HEADER = 9
    }
}
