@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, EngineApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.InterfaceKind
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.beside
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A connection that must use one kind of interface: this host's loopback interface is of none of them, so only an unconfined one reaches it. */
class AppleOnANetworkTests {
    private fun on(pin: NetworkPin): NetworkBinding = (AroundVpn.Never.beside(DefaultIs.NoVpn) as BesideDefault.May).on(pin)

    private suspend fun reach(
        port: Int,
        binding: NetworkBinding,
        transport: TransportConfig = TransportConfig.Default.leaked(),
    ) {
        val client = TcpConnection.allocate(TcpConfig.client(transport), binding)
        try {
            client.open(Dial("127.0.0.1", port))
        } finally {
            client.close()
        }
    }

    @Test
    fun aConnectionOnAKindOfInterfaceDoesNotReachWhatTheRoutesWould() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val serving = launch(Dispatchers.Default) { accepted.collect { it.close() } }
            try {
                val port = server.port().number
                reach(port, NetworkBinding.DefaultRoute)
                // It waits for such an interface to have a way there, which never comes: any time that passes will do.
                val soon = TransportConfig.Default.leaked().withConnectTimeout(200.milliseconds)
                for (kind in listOf(InterfaceKind.Wifi, InterfaceKind.Cellular, InterfaceKind.Wired)) {
                    val _ = assertFailsWith<TransportException>("$kind") { reach(port, on(NetworkPin.Kind(kind)), soon) }
                }
                val byIndex = assertFailsWith<TransportException> { reach(port, on(NetworkPin.Interface(1))) }
                assertEquals(NetworkRefusal.CannotChoose, assertIs<TransportFailure.Connect.NoAllowedNetwork>(byIndex.failure).why)
            } finally {
                server.close()
                serving.cancel()
            }
        }
}
