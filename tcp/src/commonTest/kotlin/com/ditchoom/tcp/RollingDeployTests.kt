@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ScopeItemEnded
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A rolling deploy, as a sample: a server stops accepting, then drains its connections over a window. Each connection's
 * `onDrain` says "please move" right before its graceful end, one start per slice of the window (oldest first), new connections
 * are refused, and the report names the connection that did not finish. All on the fake network and a hand clock: time moves
 * only when the test says.
 */
class RollingDeployTests {
    @Test
    fun aServerDrainsItsConnectionsOverAWindowAndTheReportSaysWhatDidNotFinish() =
        runTest {
            val net = FakeNetwork(this)
            val clock = HandClock()
            // The owner tells each connection's end as it is done: the test moves the clock only after that, so no limit passes under a goodbye in flight.
            val ended = Channel<ScopeItemEnded>(Channel.UNLIMITED)
            val serverConfig =
                clock
                    .config()
                    .leaked()
                    .observe(Scopes.Info, Observer { if (it is ScopeItemEnded) ended.trySend(it) })
            val clientConfig = TransportConfig.Default.leaked()
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), serverConfig)
            // The drain runs on the library's own threads, so the test waits on these: a handler started, a connection moved.
            val serving = Channel<Int>(Channel.UNLIMITED)
            val moved = Channel<Int>(Channel.UNLIMITED)
            val numbers = HashMap<TcpConnection, Int>()
            var accepted = 0
            lateinit var server: TcpListener
            net.host("deploy.test") {
                launch {
                    server =
                        net
                            .bindTcp(
                                owner,
                                BindTo.anyAddress(Port(7000)),
                                ServerTls.Plaintext,
                                config = serverConfig,
                            ).orReturn { fail("not bound: $it") }
                    server.serve(onDrain = {
                        // Our own "please move", written before the connection's graceful end.
                        write { writeText("please move") }.orThrow()
                        moved.send(numbers.getValue(this))
                    }) {
                        val number = accepted++
                        numbers[this] = number
                        serving.send(number)
                        awaitCancellation()
                    }
                }
            }
            net.host("backend.test") {
                launch {
                    net
                        .bindTcp(
                            standalone,
                            BindTo.anyAddress(Port(7001)),
                            ServerTls.Plaintext,
                            config = clientConfig,
                        ).orReturn { fail("not bound: $it") }
                        .serve { awaitCancellation() }
                }
            }
            runCurrent()
            val clients = ArrayList<TcpConnection>()
            repeat(4) {
                clients +=
                    net
                        .connect(
                            Dial("deploy.test", 7000),
                            ClientTls.Plaintext,
                            config = clientConfig,
                        ).orReturn { fail("not connected: $it") }
                // The connection is the owner's once its handler runs: a drain that began earlier would refuse it.
                assertEquals(clients.size - 1, serving.receive())
            }
            // The server's own link to a backend that never answers its goodbye: it is the newest thing the owner holds.
            val gate = CompletableDeferred<Unit>()
            val backend =
                net
                    .connect(
                        Dial("backend.test", 7001),
                        ClientTls.Plaintext,
                        config = clientConfig,
                    ).orReturn { fail("no backend: $it") }
            val stuck = TcpOwnerTests.StuckGoodbye(backend.engine as FakeTcpConnection, gate)
            owner.holding(stuck.asTestConnection(), OnThrow.Cut).orReturn { fail("not held: $it") }
            backgroundScope.launch { stuck.queue(1, TcpOwnerTests.Blob(1_000)) }
            runCurrent()

            server.stopAccepting()
            net
                .connect(Dial("deploy.test", 7000), ClientTls.Plaintext, config = clientConfig)
                .fold({ fail("connected to a server that stopped accepting") }, { Unit })

            // The window is 50 s over five connections: one starts its end every 10 s, oldest first, each with 5 s to finish.
            val report = backgroundScope.async { owner.drain(over = 50.seconds, each = Shutdown.Graceful(5.seconds)) }
            runCurrent()
            assertEquals(0, moved.receive(), "the oldest is moved first")
            assertTrue(moved.tryReceive().isFailure, "the others wait for their slice of the window")
            leaves(clients[0])
            ended.receive()
            assertIs<ScopeEnded>(
                net
                    .connectTcp(
                        owner,
                        Dial("deploy.test", 7000),
                        ClientTls.Plaintext,
                        config = serverConfig,
                    ).fold({ fail("opened on a draining owner") }, { it }),
            )
            assertSame(ScopeEnd.Drained, assertIs<ScopeEnded>(owner.refusal()).by)

            for (slice in 1..3) {
                clock.advance(10.seconds)
                assertEquals(slice, moved.receive(), "one more connection per slice, oldest first")
                assertTrue(moved.tryReceive().isFailure)
                leaves(clients[slice])
                ended.receive()
            }
            // The backend link's slice: it cannot say goodbye, so the drain waits for its own limit and then cuts it.
            clock.advance(10.seconds)
            stuck.closeAsked.await()
            assertTrue(!report.isCompleted, "the drain waits for the stuck link's own limit")
            clock.advance(5.seconds)
            val incomplete = assertIs<ShutdownReport.Incomplete>(report.await())
            val left = assertIs<TcpUnfinished>(incomplete.unfinished.single(), "only the backend link did not finish")
            assertSame(UnfinishedWhy.LimitReached, left.why)
            assertEquals(1_000L, left.notSent.inWholeBytes)
            assertEquals(0, incomplete.unseen)
        }

    /** What a client does when its server says "please move": it reads the line and closes its end. */
    private suspend fun leaves(client: TcpConnection) {
        assertEquals("please move", client.readString(deadline = 10.seconds))
        client.closeInBackground()
    }
}
