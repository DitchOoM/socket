@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.ConnectPacing
import com.ditchoom.socket.HostResolver
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.NameResolution
import com.ditchoom.socket.Resolution
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicCandidateLoss
import com.ditchoom.socket.quic.QuicCandidateRace
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.ServerEarlyData
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.session.QuicSessionTicket
import com.ditchoom.socket.quic.session.QuicSessionTicketState
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.trace.EndedFlight
import com.ditchoom.socket.trace.FlightEvidence
import com.ditchoom.socket.trace.FlightSide
import com.ditchoom.socket.trace.TraceEvent
import com.ditchoom.socket.trace.TracePath
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import com.ditchoom.socket.udp.UdpSocket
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
import kotlin.time.TimeSource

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
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aNamedPeerWhoseFirstAddressNeverAnswersCostsOneAttemptDelayRatherThanTheConnectBudget() =
        recordedBlocking {
            serving(options) { listener ->
                val asked = CompletableDeferred<String>()
                val resolver =
                    HostResolver { host ->
                        asked.complete(host)
                        Resolution.Resolved(listOf(v4(BLACKHOLE), v4(LOOPBACK)))
                    }
                val config =
                    TransportConfig.Default
                        .withNameResolution(
                            NameResolution.Via(resolver),
                        ).withConnectPacing(ConnectPacing.Staggered.RECOMMENDED)
                val started = TimeSource.Monotonic.markNow()
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(
                        connectQuicOnCore(QuicPeer.Named(NAME, listener.port), options, config, 30.seconds),
                    )
                val elapsed = started.elapsedNow()
                assertEquals(NAME, withTimeout(1.seconds) { asked.await() }, "the name went through the transport's resolver")
                val race = assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were resolved, so this was a race")
                assertEquals(QuicEndpoint(v4(LOOPBACK), listener.port), race.winner, "lost: ${race.lost}")
                assertEquals(listOf(QuicEndpoint(v4(BLACKHOLE), listener.port)), race.lost.map { it.endpoint })
                assertTrue(elapsed < 15.seconds, "a candidate that never answers costs one attempt delay, not the 30s budget: $elapsed")
                assertEquals(
                    ApplicationProtocol("test"),
                    connected.value.handshake.applicationProtocol,
                    "the winner is an established connection",
                )
                connected.value.close(QuicCloseChoice.Immediate())
            }
        }

    /**
     * A candidate still handshaking when another wins is abandoned at once: its connection ends as the race is decided,
     * not on its own handshake timeout, so it sends nothing more and holds no socket.
     */
    @Test
    fun anAbandonedCandidateEndsAsTheRaceIsDecided() =
        recordedBlocking {
            serving(options) { listener ->
                val peer =
                    QuicPeer.Candidates(
                        listOf(QuicEndpoint(v4(BLACKHOLE), listener.port), QuicEndpoint(v4(LOOPBACK), listener.port)),
                        "localhost",
                    )
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(
                        connectQuicOnCore(peer, options, TransportConfig.Default, 30.seconds),
                    )
                val race = assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were offered, so this was a race")
                assertIs<QuicCandidateLoss.Abandoned>(race.lost.single(), "the blackhole was still handshaking when loopback won")
                val blackhole = UdpSocket.resolve(BLACKHOLE, listener.port).toPathKey()
                val ended = withTimeoutOrNull(ABANDON_BOUND) { while (!endedSendingTo(blackhole)) delay(10) }
                assertTrue(ended != null, "the abandoned candidate's connection was still open $ABANDON_BOUND after the race")
                connected.value.close(QuicCloseChoice.Immediate())
            }
        }

    /**
     * A client connection that sent to [peer] ended since the test began: this test's own, as the evidence also keeps
     * whatever another test's connection hands it on ending while this one runs.
     */
    private fun endedSendingTo(peer: PathKey): Boolean {
        val path = TracePath(peer.family, peer.port, peer.hi, peer.lo)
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
            serving(options) { first ->
                serving(options) { second ->
                    val jobs = listOf(launch { first.hold() }, launch { second.hold() })
                    val candidates = listOf(QuicEndpoint(v4(LOOPBACK), first.port), QuicEndpoint(v4(LOOPBACK), second.port))
                    val connected =
                        assertIs<QuicConnect.Connected<QuicConnection>>(
                            connectQuicOnCore(
                                QuicPeer.Candidates(candidates, "localhost"),
                                options,
                                TransportConfig.Default.withConnectPacing(ConnectPacing.Simultaneous),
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
                    connected.value.close(QuicCloseChoice.Immediate())
                    jobs.forEach { it.cancel() }
                }
            }
        }

    @Test
    @OptIn(ExperimentalAtomicApi::class)
    fun anEarlyDataBlockRunsOncePerCandidateTheRaceReaches() =
        recordedBlocking {
            val early = options.copy(earlyData = ServerEarlyData.Accepted)
            serving(early) { listener ->
                val job = launch { listener.hold() }
                val ticket = firstTicket(listener.port, early)
                val runs = AtomicInt(0)
                val resuming =
                    early.copy(
                        resumption =
                            QuicResumption.ResumeWithEarlyData(ticket) {
                                runs.incrementAndFetch()
                                openStream().orFail().send.finishOrFail()
                            },
                    )
                // A blackhole first, so the race really reaches both candidates: the block runs at the top of every
                // attempt, before that attempt has heard anything, and the second candidate starts one attempt delay
                // later and wins.
                val peer =
                    QuicPeer.Candidates(
                        listOf(QuicEndpoint(v4(BLACKHOLE), listener.port), QuicEndpoint(v4(LOOPBACK), listener.port)),
                        "localhost",
                    )
                val connected =
                    assertIs<QuicConnect.Connected<QuicConnection>>(connectQuicOnCore(peer, resuming, TransportConfig.Default, 30.seconds))
                assertIs<QuicCandidateRace.Raced>(connected.race, "two candidates were offered, so this was a race")
                assertEquals(
                    2,
                    runs.load(),
                    "a 0-RTT block belongs to a connection attempt: each candidate is its own connection with its own " +
                        "first flight, so a raced connect runs the block once per candidate it reaches",
                )
                connected.value.close(QuicCloseChoice.Immediate())
                job.cancel()
            }
        }

    /** A full-handshake connection to [port] that returns the ticket its server issued. */
    private suspend fun firstTicket(
        port: Int,
        options: QuicOptions,
    ): QuicSessionTicket {
        val client = connectCore(port, loops = loops, options = options)
        try {
            val issued = withTimeout(10.seconds) { client.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
            return assertIs<QuicSessionTicketState.Issued>(issued).ticket
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun QuicListener.hold() = serve { awaitCancellation() }

    private suspend fun serving(
        serverOptions: QuicOptions,
        block: suspend (QuicListener) -> Unit,
    ) {
        val served = serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), serverOptions) { listener -> block(listener) }
        assertIs<QuicServe.Serving<Unit>>(served)
    }

    private fun v4(ip: String) = ResolvedAddress(ip, IpFamily.V4)

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /** RFC 5737 documentation address: nothing routes it, so a candidate there never answers. */
        const val BLACKHOLE = "192.0.2.1"
        const val NAME = "candidate-race.invalid"

        /** Far below the loser's handshake timeout, far above a close on a loaded host. */
        val ABANDON_BOUND = 3.seconds

        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
                migration = MigrationPolicy.Manual,
            )
    }
}
