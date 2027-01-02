package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Zone
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** A link-local IPv6 address belongs to one interface, named by its zone: a listener listens on it there. */
class LinkLocalListenTests {
    /** The link-local addresses of up to two different interfaces, whichever this machine has. */
    private fun addressesUnderTest(test: String): List<String> {
        val chosen = linkLocalAddressesWithZones().distinctBy { it.substringAfter('%') }.take(2)
        if (chosen.isEmpty()) println("SKIPPED $test: this machine has no link-local IPv6 address that answers a connect of its own")
        return chosen
    }

    /** [text] with its zone as the interface's number: a listener and a connect take either form. */
    private fun byNumber(text: String): String = "${text.substringBefore('%')}%${interfaceIndex(text.substringAfter('%'))}"

    private fun within10s() = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)

    private suspend fun listensAndAnswers(
        asked: IpAddress,
        dialled: String,
    ) {
        val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
        try {
            val accepted = server.bind(BindTo.at(asked, LocalPort.Ephemeral))
            val port = server.port().number
            // A simulator has no tool to ask; the connections below say it there.
            val reported = listeningLocalAddresses(port)
            if (reported == null) {
                println("NOT READ BACK: this platform cannot say which address port $port is bound to")
            } else {
                // Not that it is the only one: some listings have other processes' listeners on this port too.
                assertTrue(reported.any { it.removePrefix("[").startsWith("fe80:") }, "asked $asked, the system reports $reported")
            }
            coroutineScope {
                val firstAccepted =
                    async {
                        val connection = accepted.first()
                        try {
                            connection.remotePort().number()
                        } finally {
                            connection.close()
                        }
                    }
                // Another process may hold 127.0.0.1 at this port and answer: whether the attempt connects says nothing. The listener is
                // asked: the first connection it gets is the one dialled to its own address afterwards.
                TcpConnection.connect(Dial("127.0.0.1", port), ClientTls.Plaintext, config = within10s()).fold({
                    it.closeInBackground()
                }, { println("127.0.0.1: $it") })
                val reached =
                    TcpConnection
                        .connect(
                            Dial(hostAsAnApplicationGivesIt(dialled), Port(port)),
                            ClientTls.Plaintext,
                            config = within10s(),
                        ).getOrElse {
                            fail("no connection to $dialled: $it")
                        }
                try {
                    assertEquals(reached.ends.local.number(), firstAccepted.await(), "127.0.0.1 reached a listener on $asked")
                } finally {
                    reached.closeInBackground()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun aListenerOnALinkLocalAddressListensThereWithItsZoneByName() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            for (text in addressesUnderTest("aListenerOnALinkLocalAddressListensThereWithItsZoneByName")) {
                for (dialled in listOf(text, byNumber(text))) listensAndAnswers(IpAddress(text), dialled)
            }
        }

    @Test
    fun aListenerOnALinkLocalAddressListensThereWithItsZoneByIndex() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            for (text in addressesUnderTest("aListenerOnALinkLocalAddressListensThereWithItsZoneByIndex")) {
                val address = assertIs<IpAddress.V6>(IpAddress(byNumber(text)))
                assertIs<Zone.Index>(address.zone)
                for (dialled in listOf(text, byNumber(text))) listensAndAnswers(address, dialled)
            }
        }

    @Test
    fun aZoneThatNamesNoInterfaceIsRefusedAtTheBind() = assertNoSuchZone("nosuch0")

    @Test
    fun aZoneNumberThatNoInterfaceHasIsRefusedAtTheBind() = assertNoSuchZone("99999")

    private fun assertNoSuchZone(zone: String) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
            try {
                val refused =
                    assertFailsWith<TransportException> { server.bind(BindTo.at(IpAddress("fe80::1%$zone"), LocalPort.Ephemeral)) }
                assertIs<TransportFailure.Listen.AddressNotLocal>(refused.failure)
            } finally {
                server.close()
            }
        }
}
