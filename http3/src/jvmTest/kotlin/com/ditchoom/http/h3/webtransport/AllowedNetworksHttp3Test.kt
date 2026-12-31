@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.InterfaceHolding
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.UdpRelayOpener
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.ScriptedNetworkMonitor
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.networkMonitorScript
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.network.withNetworkMonitor
import com.ditchoom.transport.network.withNetworks
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.connectWebTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** HTTP/3 and WebTransport hand their config's choice of networks to QUIC, and its answer back: a desktop JVM does not tell what kind its networks are. */
class AllowedNetworksHttp3Test {
    // The device is scripted: a JVM on Linux reads the kind of its networks from /sys/class/net, so the host's own would decide the refusal.
    private val config =
        TransportConfig.Default
            .withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))
            .withNetworkMonitor {
                ScriptedNetworkMonitor(
                    networkMonitorScript(
                        initialState =
                            NetworkState.Routable(
                                NetworkId.Link(NetworkKind.Other("lan0"), 2),
                                InternetAccess.Observed.Confirmed,
                            ),
                    ) {},
                )
            }

    private fun whyNot(outcome: Outcome<*, *>): NetworkRefusal {
        val failure = outcome.fold({ error("connected") }, { it })
        // A session that was not opened says it as the dial's own reason, whole.
        val dial = if (failure is SessionNotOpened.NoConnection) failure.why else failure
        return assertIs<NotOpened.NoNetwork.NoAllowedNetwork>(dial).why
    }

    @Test
    fun anHttp3DialSaysWhyNot() =
        recordedBlocking {
            assertEquals(
                NetworkRefusal.KindUntold,
                whyNot(connectHttp3(Quiche, Url.Https("https://name.invalid/").origin, config = config) { }),
            )
        }

    @Test
    fun aWebTransportDialSaysWhyNot() =
        recordedBlocking {
            val url = Url.Https("https://name.invalid/")
            assertEquals(NetworkRefusal.KindUntold, whyNot(connectWebTransport(Http3WebTransport(Quiche), url, config = config) { }))
        }

    /** A relay's socket at a proxy: a network that no machine has is refused, and none is opened on another, beside a VPN or not. */
    @Test
    fun aRelaysSocketObeysTheProxysChoice() =
        recordedBlocking {
            val nowhere = AllowedNetworks.only(InterfaceHolding(IpAddress("192.0.2.1")))
            for (around in listOf(AroundVpn.Never, AroundVpn.Allowed)) {
                val chosen = TransportConfig.Default.withNetworks(nowhere).withAroundVpn(around)
                connectionScope(chosen) {
                    val at = BindTo.at(IpAddress("0.0.0.0"), LocalPort.Ephemeral)
                    val whyNot = UdpRelayOpener.Udp.open(this, at, chosen).fold({ error("opened at ${it.localAddress}") }, { it })
                    assertIs<NotBound.NoSuchAddress.NoAllowedNetwork>(whyNot)
                }
            }
        }
}
