package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCandidateLoss
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.decodePeerKey
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.DialAnswer
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.DialRefusal
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** [DialCheck] on a QUIC connect, over real quiche and real UDP sockets, and that a connection never goes to a peer it was not asked about. */
@OptIn(ExperimentalDatagramApi::class, InternalIoApi::class)
class CoreDialCheckTests {
    private val loopback = IpAddress("127.0.0.1")
    private val refused = IpAddress("192.0.2.1")

    private suspend fun serving(block: suspend (QuicListener<QuicConnection>) -> Unit) {
        val at = BindTo.at(loopback, LocalPort.Ephemeral)
        assertIs<QuicServe.Serving<Unit>>(
            serveQuicOnCore(at, platformTlsConfig(), options.forServer(), memory = leakedMemory()) { block(it) },
        )
    }

    private fun checking(check: DialCheck) = TransportConfig.Default.leaked().withDialCheck(check)

    @Test
    fun aLiteralIsRefusedBeforeAnythingIsSent() =
        recordedBlocking {
            serving { listener ->
                val to = Dial("127.0.0.1", listener.port)
                val answer = connectQuicOnCore(to, options, checking(DialCheck.PublicAddressesOnly), 30.seconds)
                val refusal = assertIs<QuicConnect.NotAllowed>(answer).refusal
                assertEquals(DialRefusal.NotPublic(IpKind.Loopback), refusal.why)
                assertEquals(SocketAddress(loopback, Port(listener.port.number)), refusal.dialed.address)
            }
        }

    @Test
    fun aNameWhoseFirstAddressIsRefusedConnectsToTheNext() =
        recordedBlocking {
            serving { listener ->
                val asked = MutableStateFlow(emptyList<IpAddress>())
                val config =
                    checking { dial ->
                        asked.update { it + dial.address.ip }
                        if (dial.address.ip == loopback) DialAnswer.Allow else DialAnswer.Refuse(DialRefusal.Stated("no"))
                    }.withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
                val answer = connectQuicOnCore(Dial("dial-check.invalid", listener.port), options, config, 30.seconds)
                val connected = assertIs<QuicConnect.Connected<QuicConnection>>(answer)
                val race = assertIs<QuicCandidateRace.Raced>(connected.race)
                val lost = assertIs<QuicCandidateLoss.HandshakeFailed>(race.lost.single())
                assertIs<TransportFailure.Connect.NotAllowed>(assertIs<TransportException>(lost.error).failure)
                assertEquals(listOf(refused, loopback), asked.value)
                connected.value.abort(QuicAppErrorCode(0))
            }
        }

    @Test
    fun aNameWithNoAddressAllowedIsNotAllowed() =
        recordedBlocking {
            val config =
                checking { throw IllegalStateException("broken list") }
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
            val answer = connectQuicOnCore(Dial("dial-check.invalid", 443), options, config, 30.seconds)
            val why = assertIs<DialRefusal.CheckThrew>(assertIs<QuicConnect.NotAllowed>(answer).refusal.why)
            assertEquals("broken list", why.thrown.message)
        }

    /** A worker that never gets to its work, as one whose check blocks. */
    private object StuckWorker : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    @Test
    fun aCheckThatOutlastsTheConnectEndsItAsNeverSent() =
        recordedBlocking {
            val config = checking(DialCheck.PublicAddressesOnly).withEndWork(StuckWorker)
            val answer = connectQuicOnCore(Dial("127.0.0.1", 443), options, config, 200.milliseconds)
            val end = assertIs<QuicConnectionEnd.TimedOut.NeverSent>(assertIs<QuicConnect.Failed>(answer).end)
            assertEquals(QuicPreSendHold.CheckingAddress, end.held)
        }

    /** quiche as the client calls it, keeping the peer of every path it is told to probe or move to. */
    private class PeersAsked(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        val peers = MutableStateFlow(emptyList<PeerKey>())

        override fun connProbePathWith(
            conn: QuicheConn,
            localAddr: Long,
            localLen: Int,
            peerAddr: Long,
            peerLen: Int,
            initialRttNanos: Long,
        ): ProbeOutcome {
            peers.update { it + real.decodePeerKey(peerAddr) }
            return real.connProbePathWith(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos)
        }

        override fun connMigrate(
            conn: QuicheConn,
            localAddr: Long,
            localLen: Int,
            peerAddr: Long,
            peerLen: Int,
        ): MigrateOutcome {
            peers.update { it + real.decodePeerKey(peerAddr) }
            return real.connMigrate(conn, localAddr, localLen, peerAddr, peerLen)
        }
    }

    /**
     * Why a migration asks no check: it changes where the client sends from, never where to. The one way to a new peer address in QUIC
     * v1 is the server's preferred address (RFC 9000 section 9.6), which quiche 0.30.2 does not decode. Code that follows one must ask
     * the check first.
     */
    @Test
    fun aMigrationStaysWithThePeerTheConnectWasAllowedToDial() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val mover = RouteMover()
                val quiche = PeersAsked(platformQuicheApi())
                val client = connectMoving(realClock, mover, server.port, api = quiche)
                mover.move()
                client.awaitMigrations(1)
                val peers = quiche.peers.value
                assertTrue(peers.size >= 2, "a probe and a migration were seen: $peers")
                assertEquals(
                    setOf(UdpSocket.resolve(Host("127.0.0.1"), Port(server.port)).getOrElse { error("$it") }.toPeerKey()),
                    peers.toSet(),
                )
                client.connection.close(QuicError.NoError)
            }
        }

    private companion object {
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)
    }
}
