@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Zone
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET6
import platform.posix.NI_MAXHOST
import platform.posix.NI_NUMERICHOST
import platform.posix.getnameinfo
import platform.posix.if_nametoindex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A link-local IPv6 address belongs to one interface, named by its zone: a listener listens on it there. */
class AppleLinkLocalListenTests {
    /** This machine's link-local addresses with their zones (`fe80::1%lo0`), as the system lists them. */
    private fun linkLocalAddresses(): List<String> =
        memScoped {
            val first = allocPointerTo<ifaddrs>()
            if (getifaddrs(first.ptr) != 0) return@memScoped emptyList()
            val found = mutableListOf<String>()
            val text = allocArray<kotlinx.cinterop.ByteVar>(NI_MAXHOST)
            var at = first.value
            while (at != null) {
                val address = at.pointed.ifa_addr
                if (address != null && address.pointed.sa_family.toInt() == AF_INET6) {
                    val named =
                        getnameinfo(address, address.pointed.sa_len.toUInt(), text, NI_MAXHOST.toUInt(), null, 0u, NI_NUMERICHOST) == 0
                    if (named && text.toKString().startsWith("fe80:")) found += text.toKString()
                }
                at = at.pointed.ifa_next
            }
            freeifaddrs(first.value)
            found
        }

    /** The loopback interface's link-local address and the first one of another interface, whichever this machine has. */
    private fun addressesUnderTest(test: String): List<String> {
        val all = linkLocalAddresses()
        val chosen = listOfNotNull(all.firstOrNull { it.endsWith("%lo0") }, all.firstOrNull { !it.endsWith("%lo0") })
        if (chosen.isEmpty()) println("SKIPPED $test: this machine has no link-local IPv6 address")
        return chosen
    }

    private suspend fun listensAndAnswers(
        asked: IpAddress,
        dialled: String,
    ) {
        val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
        try {
            server.bind(BindTo.at(asked, LocalPort.Ephemeral))
            val port = server.port().number
            // A simulator has no tool to ask; the connections below say it there.
            val reported = listeningLocalAddresses(port)
            if (reported == null) {
                println("NOT READ BACK: this platform cannot say which address port $port is bound to")
            } else {
                assertEquals(1, reported.toSet().size, "asked $asked, the system reports $reported")
                assertTrue(reported.first().startsWith("[fe80:"), "asked $asked, the system reports $reported")
            }
            val reached = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(10.seconds))
            try {
                reached.open(Dial(dialled, port))
            } finally {
                reached.close()
            }
            val elsewhere = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(10.seconds))
            try {
                assertFailsWith<TransportException>("127.0.0.1 reached a listener on $asked") { elsewhere.open(Dial("127.0.0.1", port)) }
            } finally {
                elsewhere.close()
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun aListenerOnALinkLocalAddressListensThereWithItsZoneByName() =
        runTestNoTimeSkipping {
            for (text in addressesUnderTest("aListenerOnALinkLocalAddressListensThereWithItsZoneByName")) {
                listensAndAnswers(IpAddress(text), text)
            }
        }

    @Test
    fun aListenerOnALinkLocalAddressListensThereWithItsZoneByIndex() =
        runTestNoTimeSkipping {
            for (text in addressesUnderTest("aListenerOnALinkLocalAddressListensThereWithItsZoneByIndex")) {
                val index = if_nametoindex(text.substringAfter('%'))
                val address = assertIs<IpAddress.V6>(IpAddress("${text.substringBefore('%')}%$index"))
                assertIs<Zone.Index>(address.zone)
                listensAndAnswers(address, text)
            }
        }

    @Test
    fun aZoneThatNamesNoInterfaceIsRefusedAtTheBind() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
            try {
                val refused =
                    assertFailsWith<TransportException> { server.bind(BindTo.at(IpAddress("fe80::1%nosuch0"), LocalPort.Ephemeral)) }
                assertIs<TransportFailure.Listen.AddressNotLocal>(refused.failure)
            } finally {
                server.close()
            }
        }
}
