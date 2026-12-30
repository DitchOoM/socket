package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ObservationSequence
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.NetworkAtClose
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The network a core connection reports at its end ([QuicConnectionLife.Ended.network]): read once, as it ends, on every
 * end path, and never again. Each freeze test moves time and changes the network after the end and asserts the reported
 * value did not follow. Time is the pair's virtual clock, so `sinceLastChange` is exact to the pass.
 */
class CoreNetworkAtCloseTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
    private val wifi = NetworkId.Link(NetworkKind.Wifi, 1L)

    @Test
    fun aConnectionNobodyObservesReportsNotObservedAndSoDoesItsServer() =
        VirtualPair.with(options) { pair ->
            val served = pair.accept()
            val client = pair.client.connection.public()
            launch { client.abort(QuicError.NoError) }
            pair.runUntil { served.end() is EdgeEnd.Ended && client.life() is QuicConnectionLife.Ended }
            assertEquals(NetworkAtClose.NotObserved, endedOf(client.life()).network)
            assertEquals(NetworkAtClose.NotObserved, assertIs<EdgeEnd.Ended>(served.end()).network)
        }

    @Test
    fun anAlwaysAvailableMonitorReportsNotObserved() =
        VirtualPair.with(options, sight = { sightOf(NetworkMonitor.AlwaysAvailable, it) }) { pair ->
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals(NetworkAtClose.NotObserved, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).network)
        }

    @Test
    fun theNetworkIsFrozenAtTheEnd() {
        val monitor = SimNetworkMonitor.on(wifi)
        val sight = Made()
        VirtualPair.with(options, sight = sight.of(monitor)) { pair ->
            val watching = watch(monitor, sight)
            val client = pair.client.connection.public()
            // The link goes down, and the connection lives three seconds on it before it closes.
            monitor.set(NetworkState.Offline)
            sight.sees(NetworkState.Offline)
            pair.runFor(3.seconds)
            launch { client.close(Shutdown.Graceful(1.seconds)) }
            pair.runUntil { client.life() is QuicConnectionLife.Ended }
            val atEnd = assertIs<NetworkAtClose.Observed>(endedOf(client.life()).network)
            assertEquals(NetworkState.Offline, atEnd.observation.state)
            assertEquals(3.seconds, atEnd.sinceLastChange.inWholeSeconds.seconds, "the end reads the time since the change once")

            // The world moves on: an hour passes and the network comes back on another link.
            pair.runFor(1.hours)
            monitor.set(NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Observed.Confirmed))
            sight.sees(NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Observed.Confirmed))
            assertSame(atEnd, endedOf(client.life()).network, "the network is frozen at the end, not read again")
            watching.cancel()
        }
    }

    /** Observations that fold to the same state are density, not a change: the time since the change keeps running. */
    @Test
    fun anObservationOfTheSameStateDoesNotRestartTheTimeSinceTheChange() {
        val monitor = DenseMonitor(NetworkState.Routable(wifi, InternetAccess.Unobserved))
        val sight = Made()
        VirtualPair.with(options, sight = sight.of(monitor)) { pair ->
            val watching = watch(monitor, sight)
            // The monitor keeps no observation for a late subscriber: it is told when the watch has subscribed.
            monitor.awaitSubscribed()
            monitor.observe(NetworkState.Offline)
            sight.sawSequence(1)
            pair.runFor(5.seconds)
            monitor.observe(NetworkState.Offline)
            sight.sawSequence(2)
            pair.runFor(1.seconds)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).network)
            assertEquals(ObservationSequence(2), assertIs<NetworkObservation.Sequenced>(atEnd.observation).sequence)
            assertEquals(6.seconds, atEnd.sinceLastChange.inWholeSeconds.seconds)
            watching.cancel()
        }
    }

    /** A connection that ends before its monitor emits reports the state the connect read, which carries no position. */
    @Test
    fun anEndBeforeTheFirstObservationReportsTheConnectTimeState() {
        val monitor = SimNetworkMonitor.on(wifi)
        VirtualPair.with(options, sight = { sightOf(monitor, it) }) { pair ->
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            val atEnd = assertIs<NetworkAtClose.Observed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).network)
            assertEquals(NetworkState.Routable(wifi, InternetAccess.Unobserved), atEnd.observation.state)
            assertIs<NetworkObservation.Unsequenced>(atEnd.observation)
        }
    }

    /** An idle timeout and a handshake that never completes end the connection too, each frozen at its end. */
    @Test
    fun anIdleEndAndAFailedHandshakeAreFrozenAtTheirEnds() {
        val idleMonitor = SimNetworkMonitor.on(wifi)
        val idleSight = Made()
        VirtualPair.with(options, sight = idleSight.of(idleMonitor)) { pair ->
            val watching = watch(idleMonitor, idleSight)
            idleMonitor.set(NetworkState.Offline)
            idleSight.sees(NetworkState.Offline)
            pair.hold(End.Client)
            pair.hold(End.Server)
            pair.runUntil(within = 2.minutes) { pair.client.connection.end() is EdgeEnd.Ended }
            assertFrozen(pair, idleMonitor, idleSight, NetworkState.Offline)
            watching.cancel()
        }
        val handshakeMonitor = SimNetworkMonitor.on(wifi)
        val handshakeSight = Made()
        VirtualPair.with(options, start = PairStart.Started, sight = handshakeSight.of(handshakeMonitor)) { pair ->
            val watching = watch(handshakeMonitor, handshakeSight)
            pair.hold(End.Client)
            pair.runUntil(within = 2.minutes) { pair.client.connection.end() is EdgeEnd.Ended }
            assertFrozen(pair, handshakeMonitor, handshakeSight, NetworkState.Routable(wifi, InternetAccess.Unobserved))
            watching.cancel()
        }
    }

    /**
     * A pinned connection whose radio is reported lost, on a path that carries nothing: the report ends nothing, the idle
     * limit does, as the network lost, its radio offline; before that limit it is open.
     */
    @Test
    fun aLostPinnedRadioKeepsTheConnectionUntilItsIdleTimeoutEndsItAsNetworkLost() {
        val on = SocketPin.Network(wifi, NetworkPin.Handle(1L))
        val states = MutableStateFlow<RadioNow>(RadioNow.Attached(on))
        val pin = FirstPin.Radio(NetworkKind.Wifi, on, states)
        lateinit var sight: NetworkSight
        VirtualPair.with(options, sight = { clock -> sightOf(pin, NetworkMonitor.AlwaysAvailable, clock).also { sight = it } }) { pair ->
            val watching = Job(coroutineContext[Job])
            CoroutineScope(
                coroutineContext + watching,
            ).watchRadio(pin, besideTheDefault(cable), sight, coroutineContext + watching, { _, _ -> }, pair.client.connection::network)
            sight.sees(NetworkState.Routable(pin.pin.id, InternetAccess.Unobserved))
            pair.runFor(2.seconds)
            pair.defaultDark = true
            val lostAt = pair.now()
            states.value = RadioNow.Lost
            sight.sees(NetworkState.Offline)
            pair.runFor(10.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "a lost radio's report ended the connection")
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
            assertSame(ConnEnd.NetworkLost, ended.end, "the idle timeout, named for the radio it lost")
            assertTrue(pair.now() - lostAt <= 32.seconds.inWholeNanoseconds, "later than the idle limit")
            val atEnd = assertIs<NetworkAtClose.Observed>(ended.network)
            assertEquals(NetworkState.Offline, atEnd.observation.state)
            watching.cancel()
        }
    }

    /**
     * A VPN comes up while a connection is on a radio, another takes its place, and that goes again: the network is never lost to the connection by that. What may
     * not go around one hears of each once; what may hears nothing.
     */
    @Test
    fun aVpnTakesNoPinnedRadioFromItsConnection() {
        val on = SocketPin.Network(wifi, NetworkPin.Handle(1L))
        val pin = FirstPin.Radio(NetworkKind.Wifi, on, MutableStateFlow(RadioNow.Attached(on)))
        for ((around, told) in listOf(
            AroundVpn.Never to
                listOf(
                    NetworkStands.Yet,
                    NetworkStands.BesideVpn(VpnSeen.IsOne, 8L),
                    NetworkStands.BesideVpn(VpnSeen.IsOne, 9L),
                    NetworkStands.Yet,
                ),
            AroundVpn.Allowed to listOf(NetworkStands.Yet),
        )) {
            recordedBlocking {
                val device = SimNetworkMonitor.on(cable)
                val heard = ArrayList<NetworkChange>()
                val stood = ArrayList<NetworkStands>()
                val watching = Job(coroutineContext[Job])
                CoroutineScope(coroutineContext + watching)
                    .watchRadio(
                        pin,
                        besideTheDefault(device, around),
                        NetworkSight.Unobserved,
                        coroutineContext + watching + Dispatchers.Unconfined,
                        stands = { _, now -> stood += now },
                    ) { heard += it }
                device.setNetworkId(NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Ethernet)), 8L))
                device.setNetworkId(NetworkId.Link(NetworkKind.Vpn(), 9L))
                device.setNetworkId(cable)
                assertEquals(emptyList<NetworkChange>(), heard, "$around")
                assertEquals(told, stood, "$around")
                watching.cancel()
            }
        }
    }

    private val cable = NetworkId.Link(NetworkKind.Ethernet, 5L)

    /** What bounds a connection on a radio while the default network is the one [device] says. */
    private fun besideTheDefault(
        device: NetworkMonitor,
        around: AroundVpn = QUIC_AROUND_VPN,
    ) = AllowedRoutes(AllowedNetworks.All, around, Dialed.Target(Dial("192.0.2.1", 443)), device)

    private fun besideTheDefault(network: NetworkId) = besideTheDefault(SimNetworkMonitor.on(network))

    private suspend fun assertFrozen(
        pair: VirtualPair,
        monitor: SimNetworkMonitor,
        made: Made,
        state: NetworkState,
    ) {
        val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
        val atEnd = assertIs<NetworkAtClose.Observed>(ended.network)
        assertEquals(state, atEnd.observation.state)
        pair.runFor(1.hours)
        monitor.set(NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Observed.Confirmed))
        made.sees(NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Observed.Confirmed))
        assertSame(atEnd, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).network)
    }

    /** The sight the pair's client was made with, on the client's loop clock. */
    private class Made {
        lateinit var sight: NetworkSight

        fun of(monitor: NetworkMonitor): (LoopClock) -> NetworkSight = { clock -> sightOf(monitor, clock).also { sight = it } }
    }

    /**
     * The client's watch of [monitor], on the pair's own thread, as the connect starts it on the setup lane; stopped when
     * the test's body returns, as the connection's scope stops it.
     */
    private fun CoroutineScope.watch(
        monitor: NetworkMonitor,
        made: Made,
    ): Job {
        val watching = Job(coroutineContext[Job])
        CoroutineScope(coroutineContext + watching).watchForEnd(monitor, made.sight, coroutineContext + watching)
        return watching
    }

    /** Suspends until the watch has put an observation of [state] in the sight: the library's own event, not a count of yields. */
    private suspend fun NetworkSight.sees(state: NetworkState) = watched().awaitObserved { it.state == state }

    private suspend fun Made.sees(state: NetworkState) = sight.sees(state)

    private suspend fun NetworkSight.sawSequence(sequence: Long) =
        watched().awaitObserved { it is NetworkObservation.Sequenced && it.sequence == ObservationSequence(sequence) }

    private suspend fun Made.sawSequence(sequence: Long) = sight.sawSequence(sequence)

    private fun NetworkSight.watched(): NetworkSight.Watched = assertIs<NetworkSight.Watched>(this)

    private fun endedOf(life: QuicConnectionLife): QuicConnectionLife.Ended = assertIs<QuicConnectionLife.Ended>(life)

    /** A monitor that reports every platform observation, including ones that fold to the same state. */
    private class DenseMonitor(
        initial: NetworkState,
    ) : NetworkMonitor {
        private val now = MutableStateFlow(initial)
        override val state: StateFlow<NetworkState> = now
        private val emitted = MutableSharedFlow<NetworkObservation>(extraBufferCapacity = 64)
        override val observations: Flow<NetworkObservation> = emitted
        private var sequence = 0L

        suspend fun observe(newState: NetworkState) {
            now.value = newState
            emitted.emit(NetworkObservation.Sequenced(newState, ObservationSequence(++sequence)))
        }

        /** Suspends until a collector has subscribed to [observations]: an emission before that is lost. */
        suspend fun awaitSubscribed() {
            emitted.subscriptionCount.first { it > 0 }
        }

        override fun close() {}
    }
}
