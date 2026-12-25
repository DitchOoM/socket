@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ObservationSequence
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.NetworkAtClose
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.PinnedRadioUnavailable
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A pinned connection's radio request and network over its whole life: let go exactly once however the connect or the
 * connection ends (cancelled while it waits, a candidate that lost its race, a close, an idle end); a lost radio ends the
 * connection nothing (a hint: its socket's own error or the idle timeout does); and the network it reports at its end is its radio's, not the
 * default route's.
 */
class CorePinnedRadioLifeTests {
    private val jdkLoops = LoopSet(1, clock = realClock, stack = jdkStackOfThisRuntime(), links = RigLinks()::links)

    @AfterTest
    fun closeLoops() = jdkLoops.close()

    private val pinnedWifi = coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi))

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
            withCoreEchoServer(realClock) { server ->
                val asks = AtomicInteger()
                val radios =
                    FakeRadios(answer = { _, pin, radios ->
                        // The first candidate's radio never answers: the second wins the race, and the first is cancelled.
                        if (asks.getAndIncrement() == 0) awaitCancellation()
                        RadioAnswer.Attached(pin, radios.states)
                    })
                val peer =
                    candidatesDial(
                        listOf(
                            SocketAddress(IpAddress("127.0.0.2"), Port(server.port)),
                            SocketAddress(IpAddress(RIG_LOOPBACK), Port(server.port)),
                        ),
                        "localhost",
                    )
                val won =
                    connectOnTheCore(
                        peer,
                        pinnedWifi,
                        TransportConfig.Default.leaked(),
                        ConnectDeadline.after(RIG_WAIT, realClock.clocks),
                        BufferPool.io,
                        radios.source,
                        jdkLoops,
                    )
                val winner = assertIs<QuicConnect.Connected<CoreQuicConnection>>(won).value
                radios.awaitRelease()
                assertEquals(1, radios.releases, "the losing candidate's request is let go; the winner's is held")
                winner.close(Shutdown.Immediate)
                radios.awaitRelease()
                assertEquals(2, radios.releases)
            }
        }

    @Test
    fun theRequestIsLetGoOnceWhenAPinnedConnectionClosesAndOnceWhenItGoesIdle() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val radios = FakeRadios()
                val client = pinnedConnect(server.port, pinnedWifi, radios.source, jdkLoops)
                val public = client.connection.public()
                public.close(Shutdown.Graceful(1.seconds))
                radios.awaitRelease()
                assertEquals(1, radios.releases, "a closed connection lets its request go once")
            }
            withCoreEchoServer(realClock) { server ->
                val radios = FakeRadios()
                var silent: Silent? = null
                val client =
                    pinnedConnect(
                        server.port,
                        pinnedWifi.withIdleTimeout((IdleTimeout.After.of(1.seconds) as IdleTimeout.After.Made.Ok).timeout),
                        radios.source,
                        jdkLoops,
                    ) { io ->
                        Silent(io).also { silent = it }
                    }
                silent?.dead = true
                val end = withTimeout(RIG_WAIT) { client.connection.public().awaitEnd() }
                assertIs<QuicConnectionEnd.TimedOut.Idle>(end)
                radios.awaitRelease()
                assertEquals(1, radios.releases, "an idle connection lets its request go once")
            }
        }

    /**
     * The platform's report that the radio's network is lost is a hint: the pinned socket may carry still, and the
     * connection lives and delivers on it, and is not moved to another network. Only the socket's own error, the close, the
     * peer or the idle timeout end it (the idle one, named for the lost network, is `CoreNetworkAtCloseTests`' on virtual time).
     */
    @Test
    fun aLostRadioReportEndsNothingAndThePinnedConnectionStillDelivers() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val radios = FakeRadios()
                val client = pinnedConnect(server.port, pinnedWifi, radios.source, jdkLoops)
                val public = client.connection.public()
                radios.states.value = RadioNow.Lost
                val stream = client.connection.openStream()
                stream.writeAvailableAndFree(
                    BufferPool.io.allocate(4.bytes).apply {
                        writeInt(7)
                        resetForRead()
                    },
                    5.seconds,
                )
                val echoed = withTimeout(RIG_WAIT) { stream.read(5.seconds).bufferOrNull() }
                assertIs<ReadBuffer>(echoed, "the pinned socket carried on after the report")
                echoed.freeIfNeeded()
                assertIs<QuicConnectionLife.Open>(public.life(), "the report ended the connection")
                public.abort(QuicError.NoError)
            }
        }

    @Test
    fun aPinnedConnectionReportsItsRadiosNetworkNotTheDefaultRoutes() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val defaultRoute = SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Cellular, 99L))
                val options = pinnedWifi.withNetworkMonitor(NetworkMonitorSource.Supplied(defaultRoute))
                val client = pinnedConnect(server.port, options, FakeRadios().source, jdkLoops)
                val public = client.connection.public()
                public.close(Shutdown.Graceful(1.seconds))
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
            withCoreEchoServer(realClock) { server ->
                val monitor = RendezvousMonitor(NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved))
                val options = coreTestOptions.withNetworkMonitor(NetworkMonitorSource.Supplied(monitor))
                val client = pinnedConnect(server.port, options, FakeRadios().source, jdkLoops)
                withTimeout(RIG_WAIT) { monitor.emitted.subscriptionCount.first { it > 0 } }
                // Each emit hands its value to the watch; the second returns only once the watch took the first in.
                monitor.observe(NetworkState.Offline)
                monitor.observe(NetworkState.Offline)
                val public = client.connection.public()
                public.close(Shutdown.Graceful(1.seconds))
                val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<QuicConnectionLife.Ended>(public.life()).network)
                assertEquals(NetworkState.Offline, atEnd.observation.state)
                assertIs<NetworkObservation.Sequenced>(atEnd.observation)
            }
        }

    @Test
    fun aPinnedConnectOnALentChannelIsRefusedAsASharedPortBeforeItAsksForTheRadio() =
        quiche {
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(RIG_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            try {
                val radios = FakeRadios()
                val refused =
                    assertFailsWith<QuicRefusedException> {
                        coreConnect(
                            host = Host(RIG_LOOPBACK),
                            port = RIG_PORT_UNUSED,
                            identity = Host("localhost"),
                            options = pinnedWifi,
                            factory = leakedMemory(),
                            api =
                                com.ditchoom.quic.quiche
                                    .loadQuicheApi(),
                            deadline = ConnectDeadline.after(RIG_WAIT, realClock.clocks),
                            readPolicy = Deadline.Within(RIG_WAIT),
                            writePolicy = Deadline.Within(RIG_WAIT),
                            ride = ClientRide.Lent(lentChannelOf(shared.quic)),
                            radios = radios.source,
                            loops = realClock.loops,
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
            DatagramRefusal.LinkRefusal.NetworkGone,
            DatagramRefusal.PeerRefusal.Unreachable.Host,
            DatagramRefusal.Pin.NetworkGone,
            DatagramRefusal.Pin.Unpinnable,
        )) {
            val raised = assertIs<Raised.RadioUnavailable>(pinned.openRefusedAs(refusal), "$refusal")
            assertSame(refusal, assertIs<LinkSocketRefused>(assertIs<PinnedRadioUnavailable.NoPath>(raised.reason).cause).refusal)
            assertIs<Raised.Thrown>(FirstPin.Default.openRefusedAs(refusal), "$refusal unpinned")
        }
        assertIs<Raised.SocketRefused>(pinned.openRefusedAs(DatagramRefusal.Address.InUse))
    }

    private fun anyHandle() =
        com.ditchoom.quic.quiche.core.udp.PinHandle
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
