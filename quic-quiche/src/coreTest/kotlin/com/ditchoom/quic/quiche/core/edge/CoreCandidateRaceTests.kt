@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.QuicCandidateLoss
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.quiche.toTracePath
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.EndedFlight
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Racing QUIC handshakes across a peer's candidate endpoints on the core, against real quiche and real UDP sockets:
 * a name is resolved through the transport's resolver, an address that never answers costs one attempt delay and not the
 * connect budget, a simultaneous race over two live peers keeps one connection and closes the other, and a 0-RTT block
 * runs once per candidate the race reaches.
 *
 * Addresses come from the documentation ranges (RFC 5737 `192.0.2.0/24`, RFC 3849 `2001:db8::/32`): nothing routes
 * them, so an attempt to one is dropped or refused. A dead first candidate in a two-family list is
 * `CoreEntryTests.aDeadFirstCandidateCostsOneAttemptAndTheLiveOneWins`.
 */
class CoreCandidateRaceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aNamedPeerWhoseFirstAddressNeverAnswersCostsOneAttemptDelayRatherThanTheConnectBudget() =
        recordedBlocking {
            serving(options.forServer()) { listener ->
                val asked = CompletableDeferred<String>()
                val resolver =
                    HostResolver { host ->
                        asked.complete(host.toString())
                        Resolution.Resolved(listOf(v4(BLACKHOLE), v4(LOOPBACK)))
                    }
                val config =
                    TransportConfig.Default
                        .leaked()
                        .withNameResolution(
                            NameResolution.Via(resolver),
                        ).withConnectPacing(ConnectPacing.Staggered.RECOMMENDED)
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(
                        connectQuicOnCore(Dial(NAME, listener.port), options, config, 30.seconds),
                    )
                assertEquals(NAME, withTimeout(1.seconds) { asked.await() }, "the name went through the transport's resolver")
                val race = assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were resolved, so this was a race")
                assertEquals(SocketAddress(v4(LOOPBACK), Port(listener.port.number)), race.winner, "lost: ${race.lost}")
                assertEquals(listOf(SocketAddress(v4(BLACKHOLE), Port(listener.port.number))), race.lost.map { it.endpoint })
                // Still handshaking when the live one won: it cost its attempt delay, not the budget (which would end it as HandshakeFailed).
                assertIs<QuicCandidateLoss.Abandoned>(race.lost.single(), "lost: ${race.lost}")
                assertEquals(
                    ApplicationProtocol("test"),
                    connected.value.handshake.applicationProtocol,
                    "the winner is an established connection",
                )
                connected.value.close(Shutdown.Immediate)
            }
        }

    /**
     * A candidate still handshaking when another wins is abandoned at once: its connection ends as the race is decided,
     * not on its own handshake timeout, so it sends nothing more and holds no socket.
     */
    @Test
    fun anAbandonedCandidateEndsAsTheRaceIsDecided() =
        recordedBlocking {
            // This test reads the ended connections' events from the evidence, which a spill to files keeps as a line each.
            FlightEvidence.spillTo(null)
            serving(options.forServer()) { listener ->
                val peer =
                    candidatesDial(
                        listOf(
                            SocketAddress(v4(BLACKHOLE), Port(listener.port.number)),
                            SocketAddress(v4(LOOPBACK), Port(listener.port.number)),
                        ),
                        "localhost",
                    )
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(
                        connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), 30.seconds),
                    )
                val race = assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were offered, so this was a race")
                assertIs<QuicCandidateLoss.Abandoned>(race.lost.single(), "the blackhole was still handshaking when loopback won")
                val blackhole = UdpSocket.resolve(Host(BLACKHOLE), Port(listener.port.number)).getOrElse { error("$it") }.toPeerKey()
                val ended = withTimeoutOrNull(ABANDON_BOUND) { while (!endedSendingTo(blackhole)) delay(10) }
                assertTrue(ended != null, "the abandoned candidate's connection was still open $ABANDON_BOUND after the race")
                connected.value.close(Shutdown.Immediate)
            }
        }

    /**
     * A client connection that sent to [peer] ended since the test began: this test's own, as the evidence also keeps
     * whatever another test's connection hands it on ending while this one runs.
     */
    private fun endedSendingTo(peer: PeerKey): Boolean {
        val path = peer.toTracePath()
        return FlightEvidence.kept().any { kept ->
            kept is EndedFlight &&
                kept.side == FlightSide.Client &&
                kept.events.any { (it is TraceEvent.DgramOut && it.path == path) || (it is TraceEvent.DgramOverwritten && it.path == path) }
        }
    }

    @Test
    fun aSimultaneousRaceAgainstTwoLivePeersKeepsOneAndClosesTheOther() =
        recordedBlocking {
            // Two servers, so both candidates answer: the only shape in which a race yields a second established
            // connection that has to be closed.
            serving(options.forServer()) { first ->
                serving(options.forServer()) { second ->
                    val jobs = listOf(launch { first.hold() }, launch { second.hold() })
                    val candidates =
                        listOf(SocketAddress(v4(LOOPBACK), Port(first.port.number)), SocketAddress(v4(LOOPBACK), Port(second.port.number)))
                    val connected =
                        assertIs<QuicConnect.Connected<QuicConnection>>(
                            connectQuicOnCore(
                                candidatesDial(candidates, "localhost"),
                                options,
                                TransportConfig.Default.leaked().withConnectPacing(ConnectPacing.Simultaneous),
                                30.seconds,
                            ),
                        )
                    val race = assertIs<QuicCandidateRace.Raced>(connected.race)
                    assertTrue(race.winner in candidates, "the winner is one of the two peers: ${race.winner}")
                    val loss = race.lost.single()
                    assertTrue(
                        loss is QuicCandidateLoss.ClosedAsLate ||
                            loss is QuicCandidateLoss.Abandoned ||
                            loss is QuicCandidateLoss.NeverAttempted,
                        "the loser was closed or abandoned, never left as a second connection nobody owns: $loss",
                    )
                    assertTrue(race.winner != loss.endpoint, "the winner cannot also be the loser")
                    assertEquals(
                        ApplicationProtocol("test"),
                        connected.value.handshake.applicationProtocol,
                        "the surviving connection is usable",
                    )
                    connected.value.close(Shutdown.Immediate)
                    jobs.forEach { it.cancel() }
                }
            }
        }

    @Test
    @OptIn(ExperimentalAtomicApi::class)
    fun anEarlyDataBlockRunsOncePerCandidateTheRaceReaches() =
        recordedBlocking {
            serving(options.forServer().withEarlyData(ServerEarlyData.Accepted)) { listener ->
                val job = launch { listener.hold() }
                val ticket = firstTicket(listener.port.number, options)
                val runs = AtomicInt(0)
                val resuming =
                    options.withResumption(
                        QuicResumption.ResumeWithEarlyData(ticket) {
                            runs.incrementAndFetch()
                            open().orFail().send.finishOrFail()
                        },
                    )
                // A blackhole first, so the race really reaches both candidates: the block runs at the top of every
                // attempt, before that attempt has heard anything, and the second candidate starts one attempt delay
                // later and wins.
                val peer =
                    candidatesDial(
                        listOf(
                            SocketAddress(v4(BLACKHOLE), Port(listener.port.number)),
                            SocketAddress(v4(LOOPBACK), Port(listener.port.number)),
                        ),
                        "localhost",
                    )
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(
                        connectQuicOnCore(peer, resuming, TransportConfig.Default.leaked(), 30.seconds),
                    )
                assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were offered, so this was a race")
                assertEquals(
                    2,
                    runs.load(),
                    "a 0-RTT block belongs to a connection attempt: each candidate is its own connection with its own " +
                        "first flight, so a raced connect runs the block once per candidate it reaches",
                )
                connected.value.close(Shutdown.Immediate)
                job.cancel()
            }
        }

    /** A full-handshake connection to [port] that returns the ticket its server issued. */
    private suspend fun firstTicket(
        port: Int,
        options: QuicClientOptions,
    ): QuicSessionTicket {
        val client = connectCore(realClock, port, loops = loops, options = options)
        try {
            val issued = withTimeout(10.seconds) { client.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
            return assertIs<QuicSessionTicketState.Issued>(issued).ticket
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun QuicListener.hold() = serve { awaitCancellation() }

    private suspend fun serving(
        serverOptions: QuicServerOptions,
        block: suspend (QuicListener) -> Unit,
    ) {
        val served =
            serveQuicOnCore(
                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                platformTlsConfig(),
                serverOptions,
                memory = leakedMemory(),
            ) { listener -> block(listener) }
        assertIs<QuicServe.Serving<Unit>>(served)
    }

    private fun v4(ip: String) = IpAddress(ip)

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /** RFC 5737 documentation address: nothing routes it, so a candidate there never answers. */
        const val BLACKHOLE = "192.0.2.1"
        const val NAME = "candidate-race.invalid"

        /** Far below the loser's handshake timeout, far above a close on a loaded host. */
        val ABANDON_BOUND = 3.seconds

        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(MigrationPolicy.Manual)
    }
}
