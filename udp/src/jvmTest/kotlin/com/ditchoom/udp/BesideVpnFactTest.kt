@file:OptIn(
    InternalAddressApi::class,
    InternalSocketApi::class,
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    EngineApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.NetworkTraits
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkBesideVpn
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.DeviceNetworks
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkChoice
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.beside
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.wayOver
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.net.NetworkInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A UDP channel on a network of the app's choice, and a VPN that comes up beside it: the channel goes on, and its observer hears of each VPN once. */
class BesideVpnFactTest {
    /** The loopback interface, put on it as on a network, and what stands beside it as the test says. */
    private class Loopback : NetworkHold {
        val stands = MutableStateFlow<NetworkStands>(NetworkStands.Yet)
        private val index =
            NetworkInterface
                .getNetworkInterfaces()
                .toList()
                .first { it.isUp && it.isLoopback }
                .index
        private val here =
            NetworkHere(
                NetworkTraits(CarriedBy.Kinds(InterfaceKind.Cellular), InterfaceNamed.Untold, setOf(IpAddress("127.0.0.1"))),
                NetworkPin.Interface(index),
                DefaultIs.NoVpn,
            )
        override val route: DialRoute.Over = wayOver(here, AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May)
        override val lookup: NetworkLookup get() = NetworkLookup.OffChoice

        override fun now(): NetworkStands = stands.value

        override suspend fun changed(than: NetworkStands): NetworkStands = stands.first { it != than }

        override fun release() = Unit
    }

    @Test
    fun aVpnThatComesUpBesideAChannelIsToldOnceAndTheChannelGoesOn() {
        assumeTrue("no call puts a socket on an interface here", !System.getProperty("os.name").startsWith("Windows"))
        val network = Loopback()
        val facts = Channel<Observed>(Channel.UNLIMITED)
        val device =
            object : DeviceNetworks {
                override suspend fun take(
                    config: TransportConfig,
                    dialed: Dialed,
                    around: AroundVpn,
                ): NetworkTaken = NetworkTaken.On(network)
            }
        val config =
            TransportConfig.Default
                .withNetworkChoice(NetworkChoice.Of(AllowedNetworks.only(InterfaceKind.Cellular), device))
                .observe(AllLayers.Info, Observer { facts.trySend(it) })

        suspend fun nextVpn(): String {
            while (true) {
                val fact = facts.receive()
                if (fact is LinkBesideVpn) return fact.toString()
            }
        }
        runBlocking {
            withTimeout(30.seconds) {
                connectionScope(config) {
                    val channel = bindUdp().fold({ it }, { error("not bound: $it") })
                    val receives = async(start = CoroutineStart.UNDISPATCHED) { channel.receive { } }
                    network.stands.value = NetworkStands.BesideVpn(VpnSeen.IsOne, 1L)
                    val first = nextVpn()
                    // The same VPN off and on again, and then another one: the next fact is the other one's.
                    network.stands.value = NetworkStands.Yet
                    network.stands.value = NetworkStands.BesideVpn(VpnSeen.IsOne, 1L)
                    network.stands.value = NetworkStands.BesideVpn(VpnSeen.MayBeOne, 2L)
                    val second = nextVpn()
                    assertEquals(
                        listOf(true, true),
                        listOf(VpnSeen.IsOne.name in first, VpnSeen.MayBeOne.name in second),
                        "$first, then $second",
                    )
                    assertTrue(receives.isActive, "the channel goes on where it is")
                    receives.cancel()
                    channel.close()
                }
            }
        }
    }
}
