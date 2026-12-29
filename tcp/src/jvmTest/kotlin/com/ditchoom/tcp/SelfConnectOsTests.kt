@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import org.junit.Assume
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A client that connects to its own address and port: TCP lets a socket whose own source port equals the port it dials, with nobody
 * listening there, connect to itself (a simultaneous open of one socket). Written down, not changed: no behaviour of the library
 * follows from this file (the Linux answer of the library is `SelfConnectTests`, which pins the ephemeral range to force the case).
 * What the system does today:
 *
 * - Linux: the connect succeeds, and what the socket writes it reads back.
 * - macOS: the connect is refused with EINVAL (the JDK says "Invalid argument").
 *
 * The library cannot name a source port, so only a dial to a port inside the ephemeral range that nobody listens on can hit it, by
 * the kernel's own choice of source port. On macOS the library's answer to EINVAL is `AccessDenied(RoutePolicy)`, on Linux `Refused`.
 */
class SelfConnectOsTests {
    private val os = System.getProperty("os.name").orEmpty()

    private fun bound(): Int = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** The kernel's fact, with the source port chosen: bind a socket to a port and connect it to that same port. */
    @Test
    fun aSocketBoundToAPortAndConnectedToItIsConnectedToItselfOnLinuxAndRefusedOnMac() {
        Assume.assumeTrue("measured on Linux and macOS only", os.startsWith("Linux") || os.startsWith("Mac"))
        val port = bound()
        java.net.Socket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress("127.0.0.1", port))
            val address = InetSocketAddress("127.0.0.1", port)
            if (os.startsWith("Linux")) {
                socket.connect(address)
                assertEquals(port, socket.localPort)
                assertEquals(port, socket.port)
                socket.soTimeout = 5_000
                socket.getOutputStream().write(7)
                assertEquals(7, socket.getInputStream().read(), "what the socket writes it reads back")
            } else {
                val refused = assertFailsWith<java.net.SocketException> { socket.connect(address) }
                assertEquals("Invalid argument", refused.message, "macOS refuses it with EINVAL")
            }
        }
    }
}
