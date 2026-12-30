@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.h3

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.network.AndroidLocalNetworkAccess
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.androidLocalNetworkAccess
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * This module's test app targets the compile SDK and does not declare `ACCESS_LOCAL_NETWORK`, so on
 * Android 17+ it is an app the system denies the local network to. The test runs only there.
 */
@RunWith(AndroidJUnit4::class)
class AndroidLocalNetworkDeniedTest {
    @Test
    fun aQuicConnectToTheLocalNetworkFailsAtOnceNamingThePermission() {
        assumeTrue("local-network protection starts at API 37", Build.VERSION.SDK_INT >= AndroidLocalNetworkAccess.ENFORCED_FROM_API)
        assertEquals(AndroidLocalNetworkAccess.Denied, NetworkMonitor.androidLocalNetworkAccess())
        val neighbours = onLinkNeighbours()
        assumeTrue("no IPv4 network with an on-link neighbour address", neighbours.isNotEmpty())

        val (answer, took) =
            measureTimedValue {
                recordedBlocking {
                    connectionScope {
                        connectQuic(
                            Quiche,
                            Dial(neighbours.first(), 4433),
                            Alpn("test"),
                            QuicClientOptions.Default,
                            TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                        )
                    }
                }
            }

        val denied = assertIs<TransportFailure.Connect.AccessDenied>(assertIs<Unreachable>(answer.fold({ null }, { it })).why)
        assertEquals(NetworkAccess.LocalNetwork, denied.access, "the denial names the access the permission grants")
        assertTrue(took < 2.seconds, "the denial took $took, so the connect waited instead of failing on the refused send")
    }

    /** One other address in each attached IPv4 subnet: local network by any definition of it. */
    private fun onLinkNeighbours(): List<String> =
        NetworkInterface
            .getNetworkInterfaces()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address && it.networkPrefixLength in 8..30 }
            .map { own ->
                val bytes = own.address.address
                bytes[3] = (bytes[3].toInt() xor 1).toByte()
                InetAddress.getByAddress(bytes).hostAddress.orEmpty()
            }.toList()
}
