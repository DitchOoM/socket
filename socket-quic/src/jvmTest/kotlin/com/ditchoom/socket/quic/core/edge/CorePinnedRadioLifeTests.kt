@file:OptIn(com.ditchoom.socket.udp.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ObservationSequence
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.NetworkAtClose
import com.ditchoom.socket.quic.NetworkMonitorSource
import com.ditchoom.socket.quic.PinnedRadioRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicConnectionLife
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.QuicRefusedException
import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.ready.jdkStackOfThisRuntime
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.ReceiveBatch
import com.ditchoom.socket.quic.core.udp.ReceiveBatchResult
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.sim.SimNetworkMonitor
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.socket.udp.UdpSocket
import com.ditchoom.socket.udp.demultiplex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A pinned connection's radio request and network over its whole life: let go exactly once however the connect or the
 * connection ends (cancelled while it waits, a candidate that lost its race, a close, an idle end); a lost radio ends the
 * connection at once as [QuicConnectionEnd.Network.Lost]; and the network it reports at its end is its radio's, not the
 * default route's.
 */
class CorePinnedRadioLifeTests {
    private val jdkLoops = LoopSet(1, stack = jdkStackOfThisRuntime())

    @AfterTest
    fun closeLoops() = jdkLoops.close()

    private val pinnedWifi = coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Wifi))

    private fun quiche(test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        recordedBlocking { skipOnMissingNativeLib(CorePinnedRadioLifeTests::class) { test() } }

    @Test
    fun aConnectCancelledWhileItWaitsForItsRadioLetsTheRequestGo() =
        quiche {
            val waiting = CompletableDeferred<Unit>()
            val radios =
                FakeRadios(answer = { _, _, _ ->
                    waiting.complete(Unit)
                    awaitCancellation()
                })
            val connect = launch { pinnedConnect(RIG_PORT_UNUSED, pinnedWifi, radios.source, jdkLoops) }
            withTimeout(RIG_WAIT) { waiting.await() }
            connect.cancel()
            radios.awaitRelease()
            connect.join()
            assertEquals(1, radios.releases, "the request a cancelled connect waited on is let go once")
        }

    @Test
    fun aCandidateThatLostItsRaceWhileWaitingForItsRadioLetsTheRequestGo() =
        quiche {
            withCoreEchoServer { server ->
                val asks = AtomicInteger()
                val radios =
                    FakeRadios(answer = { _, pin, radios ->
                        // The first candidate's radio never answers: the second wins the race, and the first is cancelled.
                        if (asks.getAndIncrement() == 0) awaitCancellation()
                        RadioAnswer.Attached(pin, radios.states)
                    })
                val peer =
                    QuicPeer.Candidates(
                        listOf(
                            QuicEndpoint(ResolvedAddress("127.0.0.2", IpFamily.V4), server.port),
                            QuicEndpoint(ResolvedAddress(RIG_LOOPBACK, IpFamily.V4), server.port),
                        ),
                        "localhost",
                    )
                val won =
                    connectOnTheCore(
                        peer,
                        pinnedWifi,
                        TransportConfig.Default,
                        ConnectDeadline.after(RIG_WAIT),
                        BufferFactory.network(),
                        radios.source,
                        jdkLoops,
                    )
                val winner = assertIs<QuicConnect.Connected<CoreQuicConnection>>(won).value
                radios.awaitRelease()
                assertEquals(1, radios.releases, "the losing candidate's request is let go; the winner's is held")
                winner.close(QuicCloseChoice.Immediate())
                radios.awaitRelease()
                assertEquals(2, radios.releases)
            }
        }

    @Test
    fun theRequestIsLetGoOnceWhenAPinnedConnectionClosesAndOnceWhenItGoesIdle() =
        quiche {
            withCoreEchoServer { server ->
                val radios = FakeRadios()
                val client = pinnedConnect(server.port, pinnedWifi, radios.source, jdkLoops)
                val public = client.connection.public()
                public.close(QuicCloseChoice.Graceful(1.seconds))
                radios.awaitRelease()
                assertEquals(1, radios.releases, "a closed connection lets its request go once")
            }
            withCoreEchoServer { server ->
                val radios = FakeRadios()
                var silent: Silent? = null
                val client =
                    pinnedConnect(server.port, pinnedWifi.copy(idleTimeout = IdleTimeout.After(1.seconds)), radios.source, jdkLoops) { io ->
                        Silent(io).also { silent = it }
                    }
                silent?.dead = true
                val end = withTimeout(RIG_WAIT) { client.connection.public().awaitEnd() }
                assertIs<QuicConnectionEnd.TimedOut.Idle>(end)
                radios.awaitRelease()
                assertEquals(1, radios.releases, "an idle connection lets its request go once")
            }
        }

    @Test
    fun aLostRadioEndsThePinnedConnectionAtOnceAsNetworkLostOnItsRadiosNetwork() =
        quiche {
            withCoreEchoServer { server ->
                val radios = FakeRadios()
                val client = pinnedConnect(server.port, pinnedWifi, radios.source, jdkLoops)
                val public = client.connection.public()
                val lost = TimeSource.Monotonic.markNow()
                radios.states.value = RadioNow.Lost
                val end = withTimeout(RIG_WAIT) { public.awaitEnd() }
                assertIs<QuicConnectionEnd.Network.Lost>(end, "a pinned connection whose radio is gone ends as the network lost")
                assertTrue(lost.elapsedNow() < 5.seconds, "it ends at once, not at its 10 s idle timeout")
                val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<QuicConnectionLife.Ended>(public.life()).network)
                assertEquals(NetworkState.Offline, atEnd.observation.state)
            }
        }

    @Test
    fun aPinnedConnectionReportsItsRadiosNetworkNotTheDefaultRoutes() =
        quiche {
            withCoreEchoServer { server ->
                val defaultRoute = SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Cellular, 99L))
                val options = pinnedWifi.copy(networkMonitor = NetworkMonitorSource.Supplied(defaultRoute))
                val client = pinnedConnect(server.port, options, FakeRadios().source, jdkLoops)
                val public = client.connection.public()
                public.close(QuicCloseChoice.Graceful(1.seconds))
                val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<QuicConnectionLife.Ended>(public.life()).network)
                assertEquals(
                    NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, RIG_HANDLE), InternetAccess.Unobserved),
                    atEnd.observation.state,
                )
            }
        }

    /** The connect itself starts the watch of its monitor: what the monitor says before the end is what the end reports. */
    @Test
    fun theConnectWatchesItsMonitorForTheEnd() =
        quiche {
            withCoreEchoServer { server ->
                val monitor = RendezvousMonitor(NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved))
                val options = coreTestOptions.copy(networkMonitor = NetworkMonitorSource.Supplied(monitor))
                val client = pinnedConnect(server.port, options, FakeRadios().source, jdkLoops)
                withTimeout(RIG_WAIT) { monitor.emitted.subscriptionCount.first { it > 0 } }
                // Each emit hands its value to the watch; the second returns only once the watch took the first in.
                monitor.observe(NetworkState.Offline)
                monitor.observe(NetworkState.Offline)
                val public = client.connection.public()
                public.close(QuicCloseChoice.Graceful(1.seconds))
                val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<QuicConnectionLife.Ended>(public.life()).network)
                assertEquals(NetworkState.Offline, atEnd.observation.state)
                assertIs<NetworkObservation.Sequenced>(atEnd.observation)
            }
        }

    @Test
    fun aPinnedConnectOnALentChannelIsRefusedAsASharedPortBeforeItAsksForTheRadio() =
        quiche {
            val shared = UdpSocket.bind(RIG_LOOPBACK, 0, bufferFactory = BufferFactory.network()).demultiplex(this)
            try {
                val radios = FakeRadios()
                val refused =
                    assertFailsWith<QuicRefusedException> {
                        coreConnect(
                            host = RIG_LOOPBACK,
                            port = RIG_PORT_UNUSED,
                            serverName = "localhost",
                            options = pinnedWifi,
                            factory = BufferFactory.network(),
                            api =
                                com.ditchoom.socket.quic
                                    .loadQuicheApi(),
                            deadline = ConnectDeadline.after(RIG_WAIT),
                            readPolicy = ReadPolicy.Bounded(RIG_WAIT),
                            writePolicy = WritePolicy.Bounded(RIG_WAIT),
                            ride = ClientRide.Lent(lentChannelOf(shared.quic)),
                            radios = radios.source,
                        )
                    }
                assertEquals<QuicRefusal>(
                    QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Wifi, PinnedRadioRefusal.SharedPort),
                    refused.refusal,
                )
                assertEquals(emptyList(), radios.asked.toList())
            } finally {
                shared.close()
            }
        }

    /** Under a pin, no route to the peer from the radio's network is the radio offering no path, on both stacks. */
    @Test
    fun noRouteFromThePinnedRadioIsNoPathOnBothStacks() {
        val pinned =
            FirstPin.Radio(
                NetworkKind.Cellular,
                SocketPin.Network(NetworkId.KindOnly(NetworkKind.Cellular), anyHandle()),
                radiosStates(),
            )
        for (refusal in listOf(
            SocketRefusal.ENetUnreach,
            SocketRefusal.EHostUnreach,
            SocketRefusal.EPinRefused,
            SocketRefusal.EUnpinnable,
        )) {
            val cause = NativeSocketRefusal(refusal)
            val raised = assertIs<Raised.RadioUnavailable>(pinned.nativeRefused(cause), "$refusal")
            assertSame(cause, assertIs<PinnedRadioUnavailable.NoPath>(raised.reason).cause)
            assertIs<Raised.SocketRefused>(FirstPin.Default.nativeRefused(cause), "$refusal unpinned")
        }
        assertIs<Raised.SocketRefused>(pinned.nativeRefused(NativeSocketRefusal(SocketRefusal.EMsgSize)))
        val unreachable = IOException("Network is unreachable")
        assertSame(
            unreachable,
            assertIs<PinnedRadioUnavailable.NoPath>(assertIs<Raised.RadioUnavailable>(pinned.jdkOpenFailed(unreachable)).reason).cause,
        )
        assertSame(unreachable, assertIs<Raised.Thrown>(FirstPin.Default.jdkOpenFailed(unreachable)).exception)
    }

    private fun anyHandle() =
        com.ditchoom.socket.quic.core.udp.PinHandle
            .NetworkHandle(RIG_HANDLE)

    private fun radiosStates(): Flow<RadioNow> = MutableStateFlow(RadioNow.Attached)

    /** A socket that, once [dead], sends nothing and hears nothing: the path goes silent and the connection idles out. */
    private class Silent(
        val real: DatagramBatchIo,
    ) : DatagramBatchIo by real {
        @Volatile var dead = false

        override fun send(batch: SendBatch): SendBatchResult = if (dead) SendBatchResult.AllTaken else real.send(batch)

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            val got = real.receive(into)
            if (!dead || got !is ReceiveBatchResult.Got && got !is ReceiveBatchResult.GotLast) return got
            into.release()
            return ReceiveBatchResult.Nothing
        }
    }

    /** A monitor whose observations are handed over one at a time: an emit returns once the watch took it. */
    private class RendezvousMonitor(
        initial: NetworkState,
    ) : NetworkMonitor {
        private val now = MutableStateFlow(initial)
        override val state: StateFlow<NetworkState> = now
        val emitted = MutableSharedFlow<NetworkObservation>()
        override val observations: Flow<NetworkObservation> = emitted
        private var sequence = 0L

        suspend fun observe(newState: NetworkState) {
            now.value = newState
            emitted.emit(NetworkObservation.Sequenced(newState, ObservationSequence(++sequence)))
        }

        override fun close() {}
    }

    private companion object {
        const val RIG_PORT_UNUSED = 9
    }
}
