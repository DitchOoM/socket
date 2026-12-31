@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.ConnectStep
import com.ditchoom.transport.ConnectSummary
import com.ditchoom.transport.Connected
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkTotals
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.PhaseEnded
import com.ditchoom.transport.PhaseKind
import com.ditchoom.transport.PhaseStarted
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.SocketCloseAsked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.Tls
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
    private fun tcp() = tcpAvailable()

    /** Every event the config's observer sees, as it sees them. */
    private class Seen {
        val events = Channel<Observed>(Channel.UNLIMITED)

        // The memory, close-asked and unsent-limit facts have their own tests (TcpObserveTests); this suite is the connect and end order.
        val observer = Observer { if (it !is BuffersEnded && it !is SocketCloseAsked && it !is UnsentLimitUnavailable) events.trySend(it) }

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
        TransportConfig.Default.leaked().withNameResolution(
            NameResolution.Via { Resolution.Resolved(listOf(IpAddress(LOOPBACK))) },
        )

    @Test
    fun aConnectThatWins_tellsEachPhase_thenItsSummary_thenItsEndWithItsTotals() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val seen = Seen()
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            val port = server.port // a closed server's port is no longer known
            try {
                coroutineScope {
                    val serving =
                        launch {
                            server.serve {
                                val hello = BufferFactory.Default.allocate(5.bytes)
                                hello.writeText("hello")
                                hello.resetForRead()
                                write(hello).orReturn { fail("not sent: $it") }
                            }
                        }
                    val end =
                        connectTcp(
                            Dial("observed.test", port),
                            ClientTls.Plaintext,
                            config = named.observe(AllLayers.Info, seen.observer),
                        ) { readEach { } }
                            .orReturn { fail("not connected: $it") }
                    assertSame(End.PeerFinished, end)
                    serving.cancelAndJoin()
                }
            } finally {
                server.stopAccepting()
            }
            val (steps, summary) = seen.connectEvents()
            val connected = assertIs<Connected>(summary)
            val resolve = PhaseKind.Resolve("observed.test")
            val attempt = PhaseKind.Attempt(IpAddress(LOOPBACK), port.number)
            assertEquals(listOf<PhaseKind>(resolve, attempt), steps.filterIsInstance<PhaseStarted>().map { it.phase })
            assertEquals(2, connected.timing.phases.size, "plaintext has no Tls phase")
            val (resolved, attempted) = connected.timing.phases
            assertEquals(listOf(IpAddress(LOOPBACK)), assertIs<ConnectPhase.Resolve>(resolved).addresses)
            assertSame(AttemptResult.Won, assertIs<ConnectPhase.Attempt>(attempted).result)
            assertSame(Tls.None, connected.tls)
            val ended = seen.expect<Ended>()
            assertSame(End.PeerFinished, ended.end)
            assertEquals(LinkTotals(5.bytes, 0.bytes), ended.totals)
            assertEquals(connected.at, ended.at, "one link, one name")
        }

    @Test
    fun aConnectThatFails_tellsTheLostAttempt_thenConnectFailed() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val seen = Seen()
            val why =
                connectTcp(
                    Dial("observed.test", REFUSED_PORT),
                    ClientTls.Plaintext,
                    config = named.observe(AllLayers.Info, seen.observer),
                ) { }
                    .fold({ fail("connected") }, { it })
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
            val server =
                TcpListener
                    .bindLoopback(
                        0,
                        TransportConfig.Default.leaked().observe(AllLayers.Info, seen.observer),
                    ).orReturn { fail("not bound: $it") }
            try {
                coroutineScope {
                    val clients = ClientsHold()
                    val serving =
                        launch {
                            server.serve {
                                clients.awaitAClient()
                                throw bug
                            }
                        }
                    repeat(2) {
                        connectTcp(Dial(LOOPBACK, server.port), ClientTls.Plaintext) {
                            clients.holds()
                            readEach { }
                        }.orReturn { fail("not connected: $it") }
                    }
                    serving.cancelAndJoin()
                }
            } finally {
                server.stopAccepting()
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
