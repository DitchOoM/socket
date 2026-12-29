@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.InterfaceKind
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.network.withNetworks
import com.ditchoom.webtransport.connectWebTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** HTTP/3 and WebTransport hand their config's choice of networks to QUIC, and its answer back: a desktop JVM does not tell what kind its networks are. */
class AllowedNetworksHttp3Test {
    private val config = TransportConfig.Default.withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))

    private fun whyNot(outcome: Outcome<*>): NetworkRefusal {
        val failure = outcome.fold({ error("connected") }, { it })
        return assertIs<TransportFailure.Connect.NoAllowedNetwork>(assertIs<Unreachable>(failure).why).why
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
}
