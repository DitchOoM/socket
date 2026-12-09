@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.socket.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.socket.Accepted
import com.ditchoom.socket.AttemptResult
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ConnectFailed
import com.ditchoom.socket.ConnectPhase
import com.ditchoom.socket.ConnectStep
import com.ditchoom.socket.ConnectSummary
import com.ditchoom.socket.Connected
import com.ditchoom.socket.Ended
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.LinkTotals
import com.ditchoom.socket.NameResolution
import com.ditchoom.socket.PhaseEnded
import com.ditchoom.socket.PhaseKind
import com.ditchoom.socket.PhaseStarted
import com.ditchoom.socket.Resolution
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.Tls
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.readEach
import com.ditchoom.socket.receive
import com.ditchoom.socket.send
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a TCP connect, its end and a server's handler tell the observer of their config, in order, on every platform: a
 * scripted connect that wins, one that fails, and a handler that throws.
 */
class ObserverEventsTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    /** Every event the config's observer sees, as it sees them. */
    private class Seen {
        val events = Channel<Observed>(Channel.UNLIMITED)
        val observer = Observer { events.trySend(it) }

        suspend fun next(): Observed = withTimeout(10.seconds) { events.receive() }

        suspend inline fun <reified T : Observed> expect(): T = assertIs<T>(next())

        /** The connect's fine phases, then its summary, which holds every phase that ended, in order. */
        suspend fun connectEvents(): Pair<List<ConnectStep>, ConnectSummary> {
            val steps = ArrayList<ConnectStep>()
            while (true) {
                when (val e = next()) {
                    is ConnectStep -> steps += e
                    is ConnectSummary -> {
                        assertEquals(steps.filterIsInstance<PhaseEnded>().map { it.phase }, e.timing.phases)
                        return steps to e
                    }
                    else -> fail("not a connect event: $e")
                }
            }
        }
    }

    /** A name only the config's resolver knows, so the connect has a resolve phase on every platform. */
    private val named =
        TransportConfig.Default.withNameResolution(
            NameResolution.Via { Resolution.Resolved(listOf(ResolvedAddress(LOOPBACK, IpFamily.V4))) },
        )

    @Test
    fun aConnectThatWins_tellsEachPhase_thenItsSummary_thenItsEndWithItsTotals() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val seen = Seen()
            val server = ServerSocket.bind(0).orReturn { fail("not bound: $it") }
            val port = server.port // a closed server's port is no longer known
            try {
                coroutineScope {
                    val serving =
                        launch {
                            server.serve {
                                val hello = BufferFactory.Default.allocate(5)
                                hello.writeString("hello", Charset.UTF8)
                                hello.resetForRead()
                                send(hello).orReturn { fail("not sent: $it") }
                            }
                        }
                    val end =
                        ClientSocket
                            .connect("observed.test", port, named.withObserver(seen.observer)) { readEach { } }
                            .orReturn { fail("not connected: $it") }
                    assertSame(End.PeerFinished, end)
                    serving.cancelAndJoin()
                }
            } finally {
                server.close()
            }
            val (steps, summary) = seen.connectEvents()
            val connected = assertIs<Connected>(summary)
            val resolve = PhaseKind.Resolve("observed.test")
            val attempt = PhaseKind.Attempt(ResolvedAddress(LOOPBACK, IpFamily.V4), port)
            assertEquals(listOf<PhaseKind>(resolve, attempt), steps.filterIsInstance<PhaseStarted>().map { it.phase })
            assertEquals(2, connected.timing.phases.size, "plaintext has no Tls phase")
            val (resolved, attempted) = connected.timing.phases
            assertEquals(listOf(ResolvedAddress(LOOPBACK, IpFamily.V4)), assertIs<ConnectPhase.Resolve>(resolved).addresses)
            assertSame(AttemptResult.Won, assertIs<ConnectPhase.Attempt>(attempted).result)
            assertSame(Tls.None, connected.tls)
            val ended = seen.expect<Ended>()
            assertSame(End.PeerFinished, ended.end)
            assertEquals(LinkTotals(5, 0), ended.totals)
            assertEquals(connected.at, ended.at, "one link, one name")
        }

    @Test
    fun aConnectThatFails_tellsTheLostAttempt_thenConnectFailed() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val seen = Seen()
            val closedPort = ServerSocket.bind(0).orReturn { fail("not bound: $it") }.let { it.port.also { _ -> it.close() } }
            val why =
                ClientSocket
                    .connect(
                        "observed.test",
                        closedPort,
                        named.withObserver(seen.observer),
                    ).fold({ fail("connected") }, { it })
            val (steps, summary) = seen.connectEvents()
            val failed = assertIs<ConnectFailed>(summary)
            assertEquals(why, failed.failure)
            assertEquals(2, steps.filterIsInstance<PhaseStarted>().size, "a resolve and one attempt")
            assertEquals(2, failed.timing.phases.size)
            val attempt = assertIs<ConnectPhase.Attempt>(failed.timing.phases.last())
            assertEquals(why, assertIs<AttemptResult.Lost>(attempt.result).failure)
        }

    @Test
    fun aServerHandlerThatThrows_endsItsConnectionWithThrew_andTheServerGoesOn() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val seen = Seen()
            val bug = IllegalStateException("handler bug")
            val server = ServerSocket.bind(0, TransportConfig.Default.withObserver(seen.observer)).orReturn { fail("not bound: $it") }
            try {
                coroutineScope {
                    val serving = launch { server.serve { throw bug } }
                    repeat(2) {
                        ClientSocket.connect(LOOPBACK, server.port) { readEach { } }.orReturn { fail("not connected: $it") }
                    }
                    serving.cancelAndJoin()
                }
            } finally {
                server.close()
            }
            repeat(2) {
                val accepted = seen.expect<Accepted>()
                val ended = seen.expect<Ended>()
                assertSame(bug, assertIs<End.Threw>(ended.end).cause)
                assertEquals(accepted.at, ended.at)
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
