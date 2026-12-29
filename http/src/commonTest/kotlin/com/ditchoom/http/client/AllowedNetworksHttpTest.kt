@file:OptIn(InternalAddressApi::class, InternalSocketApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.BindTo
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.NetworkTraits
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.network.withNetworks
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** An HTTP client whose config lets it use only some networks, on a device that is on Wi-Fi and mobile at once. */
class AllowedNetworksHttpTest {
    private fun here(
        kind: InterfaceKind,
        index: Int,
    ) = NetworkHere(
        NetworkTraits(CarriedBy.Kinds(kind), InterfaceNamed.Untold, setOf(IpAddress("192.0.2.$index"))),
        NetworkPin.Interface(index),
        DefaultIs.NoVpn,
    )

    private val wifi = here(InterfaceKind.Wifi, 1)
    private val mobile = here(InterfaceKind.Cellular, 2)

    private fun TestScope.device(): FakeNetwork {
        val net = FakeNetwork(this)
        net.networks(wifi, mobile)
        net.host("plain.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), net.config()) {
                        serve {
                            readEach {
                                skip()
                                this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok") }.let { }
                            }.let { }
                        }
                    }.let { }
            }
        }
        return net
    }

    private fun whyNot(answer: HttpResult<*>): NetworkRefusal {
        val end = assertIs<HttpResult.NotSent>(answer).why
        return assertIs<TransportFailure.Connect.NoAllowedNetwork>(assertIs<Unreachable>(end).why).why
    }

    /** The request in the pool's open connection still goes when only its network is left; once that goes, the next is not sent over mobile. */
    @Test
    fun aClientOfWifiOnlyReusesItsConnectionAndSendsNothingOverMobileWhenWifiGoes() =
        runTest {
            val net = device()
            connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                repeat(2) { assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text)) }
                assertEquals(1 to 0, net.dialsOver(wifi) to net.dialsOver(mobile))
                net.leaves(wifi)
                assertEquals(NetworkRefusal.NoneIsHere, whyNot(http.get("http://plain.test/x", Bodies.Text)))
                assertEquals(1 to 0, net.dialsOver(wifi) to net.dialsOver(mobile))
                net.networks(wifi, mobile)
                assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text))
                assertEquals(2 to 0, net.dialsOver(wifi) to net.dialsOver(mobile))
            }
        }

    /** Two clients of one app, each with its own choice: neither ever takes the other's idle connection to the same server. */
    @Test
    fun aClientNeverTakesAConnectionOfAnotherChoice() =
        runTest {
            val net = device()
            connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))) {
                val first = httpClientOn(HttpSettings.Default, Reach.Through(net))
                assertIs<HttpResult.Success<*>>(first.get("http://plain.test/x", Bodies.Text))
                connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                    val second = httpClientOn(HttpSettings.Default, Reach.Through(net))
                    repeat(2) { assertIs<HttpResult.Success<*>>(second.get("http://plain.test/x", Bodies.Text)) }
                    assertEquals(1 to 1, net.dialsOver(wifi) to net.dialsOver(mobile))
                }
                assertIs<HttpResult.Success<*>>(first.get("http://plain.test/x", Bodies.Text))
                assertEquals(1 to 1, net.dialsOver(wifi) to net.dialsOver(mobile))
            }
        }

    /**
     * The target: the idle connection beside the VPN gets no new call, so the next request dials under the rule. Not built yet: a VPN no longer ends
     * the connection, so the pool has no word of it until the link tells it, which needs a typed fact on the link
     * and the observer (public names, open). Until then the pool lends the idle connection again.
     */
    @Ignore
    @Test
    fun aVpnThatComesUpTakesTheIdleConnectionOutOfThePool() =
        runTest {
            val net = device()
            connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text))
                net.networks(NetworkHere(wifi.traits, NetworkPin.Interface(9), DefaultIs.Vpn), wifi, mobile)
                runCurrent()
                assertEquals(NetworkRefusal.BesideVpn, whyNot(http.get("http://plain.test/x", Bodies.Text)))
                assertEquals(1, net.dialsOver(mobile))
            }
        }

    @Test
    fun aClientOfAllButMobileFailsAtOnceOnMobileAlone() =
        runTest {
            val net = device()
            net.leaves(wifi)
            connectionScope(net.config().withNetworks(AllowedNetworks.allBut(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                assertEquals(NetworkRefusal.NoneIsHere, whyNot(http.get("http://plain.test/x", Bodies.Text)))
            }
            assertEquals(0, net.dialsOver(mobile))
            assertEquals(0L, testScheduler.currentTime, "it waits for no network")
        }
}
