@file:OptIn(InternalAddressApi::class, InternalSocketApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.NetworkTraits
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.RunsBesideVpn
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.network.withNetworks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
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
        return assertIs<NotOpened.NoNetwork.NoAllowedNetwork>(assertIs<RequestNotSent.NoConnection>(end).why).why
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

    /** The idle connection beside the VPN gets no new call, so the next request dials under the rule. */
    @Test
    fun aVpnThatComesUpTakesTheIdleConnectionOutOfThePool() =
        runTest {
            val net = device()
            connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text))
                net.vpnComesUp()
                runCurrent()
                assertEquals(NetworkRefusal.BesideVpn, whyNot(http.get("http://plain.test/x", Bodies.Text)))
                assertEquals(1, net.dialsOver(mobile))
            }
        }

    private fun FakeNetwork.vpnComesUp() = networks(NetworkHere(wifi.traits, NetworkPin.Interface(9), DefaultIs.Vpn), wifi, mobile)

    /** A call that runs finishes where it is, and only then the connection is closed. The observer hears of the VPN once, however often it goes and comes. */
    @Test
    fun aCallThatRunsFinishesBesideTheVpnAndItsConnectionIsNotLentAgain() =
        runTest {
            val net = device()
            val said = ArrayList<Observed>()
            val config = net.config().observe(AllLayers.Info, Observer { said += it })
            connectionScope(config.withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                val answered = CompletableDeferred<Unit>()
                val goOn = CompletableDeferred<Unit>()
                val call =
                    async {
                        http.get("http://plain.test/x") {
                            answered.complete(Unit)
                            goOn.await()
                            var read = 0
                            body.readEach {
                                read += remaining
                                skip()
                            }
                            read
                        }
                    }
                answered.await()
                net.vpnComesUp()
                runCurrent()
                net.networks(wifi, mobile)
                runCurrent()
                net.vpnComesUp()
                runCurrent()
                goOn.complete(Unit)
                assertEquals("ok".length, assertIs<HttpResult.Success<Int>>(call.await()).value)
                assertEquals(NetworkRefusal.BesideVpn, whyNot(http.get("http://plain.test/x", Bodies.Text)))
                assertEquals(1, net.dialsOver(mobile))
            }
            runCurrent()
            assertEquals(listOf(VpnSeen.IsOne), said.filterIsInstance<RunsBesideVpn>().map { it.vpn }, "$said")
            assertEquals(1, said.filterIsInstance<Ended>().size)
        }

    /** One connection of HTTP/2 carries many calls: the one that runs finishes, the next one dials and is refused. */
    @Test
    fun aMultiplexedConnectionBesideTheVpnTakesNoNewCall() =
        runTest {
            val net = device()
            val answers = CompletableDeferred<Unit>()
            val asked = CompletableDeferred<Unit>()
            val turns = StandardTestDispatcher(testScheduler)
            net.host("h2.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                            serve {
                                ConnectionScope(backgroundScope, net.config())
                                    .serveHttp2(
                                        transport(net.config()),
                                        HttpServerOptions.Default.withDispatcher(turns),
                                    ) {
                                        asked.complete(Unit)
                                        answers.await()
                                        respond(
                                            ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty),
                                        ) { write { writeText("ok") }.let { } }
                                    }.let { }
                            }
                        }.let { }
                }
            }
            connectionScope(net.config().withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default.withVersions(Versions.Only(HttpVersion.Http2)), Reach.Through(net))
                val call = async { http.get("http://h2.test/x", Bodies.Text) }
                asked.await()
                net.vpnComesUp()
                runCurrent()
                assertEquals(NetworkRefusal.BesideVpn, whyNot(http.get("http://h2.test/x", Bodies.Text)))
                answers.complete(Unit)
                assertEquals("ok", assertIs<HttpResult.Success<String>>(call.await()).value)
                assertEquals(1, net.dialsOver(mobile))
            }
        }

    /** With the app's word the VPN changes nothing. */
    @Test
    fun withTheAppsWordTheIdleConnectionIsUsedAgainBesideTheVpn() =
        runTest {
            val net = device()
            connectionScope(net.config().withAroundVpn(AroundVpn.Allowed).withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))) {
                val http = httpClientOn(HttpSettings.Default, Reach.Through(net))
                assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text))
                net.vpnComesUp()
                runCurrent()
                assertIs<HttpResult.Success<*>>(http.get("http://plain.test/x", Bodies.Text))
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
