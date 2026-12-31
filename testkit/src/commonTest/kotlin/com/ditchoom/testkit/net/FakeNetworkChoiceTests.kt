@file:OptIn(InternalAddressApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.Dial
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.NetworkTraits
import com.ditchoom.address.Port
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossCause
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.dialAhead
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkEnd
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.RunsBesideVpn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.network.withNetworks
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A dial that may use only some networks, on a device that is on Wi-Fi and mobile at once. */
class FakeNetworkChoiceTests {
    private fun here(
        kind: InterfaceKind,
        name: String,
        index: Int,
        asDefault: DefaultIs = DefaultIs.NoVpn,
    ) = NetworkHere(
        NetworkTraits(CarriedBy.Kinds(kind), InterfaceNamed.As(InterfaceName(name)), setOf(IpAddress("192.0.2.$index"))),
        NetworkPin.Interface(index),
        asDefault,
    )

    private val wifi = here(InterfaceKind.Wifi, "wlan0", 1)
    private val mobile = here(InterfaceKind.Cellular, "rmnet0", 2)

    /** A VPN counts as the Wi-Fi it runs over. */
    private val vpn = here(InterfaceKind.Wifi, "tun0", 3, DefaultIs.Vpn)

    private fun TestScope.onBoth(): FakeNetwork {
        val net = FakeNetwork(this)
        net.networks(wifi, mobile)
        net.host("server") { launch { net.bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext) { serve { awaitCancellation() } } } }
        return net
    }

    private fun may(allowed: AllowedNetworks) = TransportConfig.Default.withNetworks(allowed)

    private suspend fun FakeNetwork.connected(allowed: AllowedNetworks): TcpConnection =
        connect(Dial("server", 80), ClientTls.Plaintext, config = may(allowed)).fold({ it }, { error("not connected: $it") })

    private suspend fun FakeNetwork.whyNot(allowed: AllowedNetworks): NetworkRefusal =
        whyNot(connect(Dial("server", 80), ClientTls.Plaintext, config = may(allowed)).fold({ error("connected") }, { it }))

    private fun whyNot(failure: Any): NetworkRefusal = assertIs<NotOpened.NoNetwork.NoAllowedNetwork>(failure).why

    @Test
    fun aDialGoesOutOverTheAllowedNetworkAndNotTheDefaultOne() =
        runTest {
            val net = onBoth()
            net.connected(AllowedNetworks.only(InterfaceKind.Cellular)).close()
            net.connected(AllowedNetworks.allBut(InterfaceName("wlan0"))).close()
            assertEquals(0, net.dialsOver(wifi))
            assertEquals(2, net.dialsOver(mobile))
        }

    /** A VPN is the default network, comes and goes: TCP stays in it unless the app says so, for all its connections or for one. */
    @Test
    fun aDialGoesAroundAVpnOnlyWithTheAppsWord() =
        runTest {
            val net = onBoth()
            val onMobile = may(AllowedNetworks.only(InterfaceKind.Cellular))

            suspend fun dial(config: TransportConfig) = net.connect(Dial("server", 80), ClientTls.Plaintext, config = config)

            suspend fun reaches(config: TransportConfig) = dial(config).fold({ it.close() }, { error("not connected: $it") })

            suspend fun refused(config: TransportConfig) = whyNot(dial(config).fold({ error("connected") }, { it }))
            reaches(onMobile)
            net.networks(vpn, wifi, mobile)
            assertEquals(NetworkRefusal.BesideVpn, refused(onMobile))
            assertEquals(1, net.dials("server"), "something was sent")
            reaches(onMobile.withAroundVpn(AroundVpn.Allowed))
            assertEquals(NetworkRefusal.BesideVpn, refused(onMobile.withAroundVpn(AroundVpn.Never)))
            assertEquals(NetworkRefusal.BesideVpn, refused(onMobile), "another connection's word is its own")
            // The VPN over an allowed network is that network, and is the first one asked.
            reaches(may(AllowedNetworks.only(InterfaceKind.Wifi)).withAroundVpn(AroundVpn.Allowed))
            assertEquals(listOf(1, 0, 2), listOf(net.dialsOver(vpn), net.dialsOver(wifi), net.dialsOver(mobile)))
            net.networks(wifi, mobile)
            reaches(onMobile)
        }

    /** A connection the system routes says nothing, and is in the VPN with the rest. */
    @Test
    fun aDialOfEveryNetworkIsTheSystemsWithAVpnToo() =
        runTest {
            val net = onBoth()
            net.networks(vpn, wifi, mobile)
            net.connected(AllowedNetworks.All).close()
            assertEquals(0, net.dialsOver(vpn) + net.dialsOver(wifi) + net.dialsOver(mobile), "put on a network, though the system picks")
        }

    @Test
    fun aDialWithNoAllowedNetworkSendsNothingAndIsOffline() =
        runTest {
            val net = onBoth()
            assertEquals(NetworkRefusal.NoneIsHere, net.whyNot(AllowedNetworks.only(InterfaceKind.Wired)))
            assertEquals(0, net.dials("server"))
            assertIs<FailureKind.Offline>(
                net.connect(Dial("server", 80), ClientTls.Plaintext, config = may(AllowedNetworks.only(InterfaceKind.Wired))).fold({
                    error("connected")
                }, { it.kind }),
            )
        }

    @Test
    fun twoConnectionsOverTwoNetworksAndTheOneWhoseNetworkGoesIsNotDialledOverTheOther() =
        runTest {
            val net = onBoth()
            val onWifi = AllowedNetworks.only(InterfaceKind.Wifi)
            val first = net.connected(onWifi)
            val second = net.connected(AllowedNetworks.only(InterfaceKind.Cellular))
            assertEquals(2, net.liveLinks)

            net.leaves(wifi)

            assertEquals(1, net.liveLinks)
            assertEquals(NetworkRefusal.NoneIsHere, net.whyNot(onWifi))
            assertEquals(1, net.dialsOver(mobile))
            first.close()
            second.close()
        }

    private suspend fun TcpConnection.lostTo(): TransportFailure.Closed.NetworkLost {
        val cause = assertIs<LossCause.Failed>(assertIs<End.Lost>(readEach { }).cause)
        return assertIs<TransportFailure.Closed.NetworkLost>(cause.failure)
    }

    private fun known(name: String) = ConnectionNetwork.Known(InterfaceName(name))

    /** Its reads and writes say which network went, and why the connection could not stay. */
    @Test
    fun aConnectionWhoseNetworkGoesSaysWhichOneItWas() =
        runTest {
            val net = onBoth()
            val connection = net.connected(AllowedNetworks.only(InterfaceKind.Cellular))
            val told = async { connection.lostTo() }
            runCurrent()
            net.leaves(mobile)
            assertEquals(known("rmnet0") to NetworkEnd.Gone, told.await().let { it.network to it.why })
            assertEquals(known("rmnet0"), connection.lostTo().network, "a later read says the same")
        }

    /** A download that began beside no VPN finishes: [AroundVpn.Never] decides where a connection starts, not when it ends. */
    @Test
    fun aVpnThatComesUpEndsNoConnectionThatRuns() =
        runTest {
            val net = onBoth()
            val onMobile = AllowedNetworks.only(InterfaceKind.Cellular)
            val download = net.connected(onMobile)
            val told = async { download.lostTo() }
            runCurrent()

            net.networks(vpn, wifi, mobile)
            runCurrent()

            assertTrue(told.isActive, "the download goes on where it is")
            assertEquals(1, net.liveLinks)
            assertEquals(1, net.dialsOver(mobile), "nothing was dialled again")
            assertEquals(NetworkRefusal.BesideVpn, net.whyNot(onMobile), "a dial that begins beside the VPN is refused as before")

            net.networks(wifi, mobile)
            runCurrent()
            assertTrue(told.isActive, "and the VPN going again changes nothing")
            net.connected(onMobile).close() // the next dial is on mobile again
            assertEquals(2, net.dialsOver(mobile))

            net.leaves(mobile)
            assertEquals(known("rmnet0") to NetworkEnd.Gone, told.await().let { it.network to it.why }, "a network that is gone ends it")
            download.close()
        }

    /** Its observer hears of a VPN beside it once, however often that goes and comes, and nothing of one that the app lets it go around. */
    @Test
    fun aConnectionTellsOfAVpnBesideItOnce() =
        runTest {
            for ((around, told) in listOf(AroundVpn.Never to listOf(VpnSeen.IsOne), AroundVpn.Allowed to emptyList())) {
                val net = onBoth()
                val said = ArrayList<Observed>()
                val config =
                    may(AllowedNetworks.only(InterfaceKind.Cellular)).withAroundVpn(around).observe(
                        AllLayers.Info,
                        Observer {
                            said +=
                                it
                        },
                    )
                val connection =
                    net
                        .connect(
                            Dial("server", 80),
                            ClientTls.Plaintext,
                            config = config,
                        ).fold({ it }, { error("not connected: $it") })
                repeat(2) {
                    net.networks(vpn, wifi, mobile)
                    runCurrent()
                    net.networks(wifi, mobile)
                    runCurrent()
                }
                val facts = said.filterIsInstance<RunsBesideVpn>()
                assertEquals(told, facts.map { it.vpn }, "$around: $said")
                assertTrue(facts.all { it.network == known("rmnet0") }, "$facts")
                connection.close()
            }
        }

    /** The next connection under the rule goes into the VPN where the choice allows it. */
    @Test
    fun theNextDialAfterTheVpnComesUpGoesIntoTheVpn() =
        runTest {
            val net = onBoth()
            val running = net.connected(AllowedNetworks.only(InterfaceKind.Cellular))
            net.networks(vpn, wifi, mobile)
            runCurrent()
            net.connected(AllowedNetworks.All).close()
            assertEquals(1, net.liveLinks, "only the one that was running")
            assertEquals(1, net.dialsOver(mobile), "the new one was the system's, in the VPN")
            running.close()
        }

    /** A connection that nobody put on a network is the system's: it ends for none of this. */
    @Test
    fun aConnectionOfEveryNetworkStaysWhenAVpnComesUp() =
        runTest {
            val net = onBoth()
            val connection = net.connected(AllowedNetworks.All)
            net.networks(vpn, wifi, mobile)
            runCurrent()
            assertEquals(1, net.liveLinks)
            connection.close()
        }

    @Test
    fun aSessionsOwnDialAsksTheChoiceToo() =
        runTest {
            val net = onBoth()
            val seen =
                TcpConnection
                    .dialAhead(
                        Dial("server", 80),
                        may(AllowedNetworks.only(InterfaceKind.Wired)),
                        ClientTls.Plaintext,
                        TcpOptions.Default,
                        Reach.Through(net),
                    ).fold({ error("connected") }, { it })
            assertEquals(NetworkRefusal.NoneIsHere, whyNot(seen))
            assertEquals(0, net.dials("server"))
        }
}
