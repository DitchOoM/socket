package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.tcp.internal.nio.util.hostLetsReuseAddrOverlapListeners
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A named port is free on an address when nothing overlapping it holds the number. A listener on IPv6 loopback does not overlap
 * IPv4 loopback, so a server may take `127.0.0.1:P` while another holds `[::1]:P` (every real kernel allows it, and a service
 * and its IPv6 twin routinely share a number).
 */
class NamedPortOtherFamilyTests {
    @Test
    fun aNamedIPv4LoopbackPortIsBoundWhileTheSameNumberIsHeldOnIPv6Loopback() =
        runBlocking {
            if (!hasIpv6Loopback()) {
                println("SKIPPED aNamedIPv4LoopbackPortIsBoundWhileTheSameNumberIsHeldOnIPv6Loopback: this host has no IPv6 loopback")
                return@runBlocking
            }
            val held = heldOnIpv6WithIpv4Free()
            held.use {
                val listener = PlatformTcpListener.allocate()
                try {
                    listener.bind(BindTo.at(IpAddress("127.0.0.1"), Port(held.localPort)))
                    assertEquals(held.localPort, listener.port().number)
                } finally {
                    listener.close()
                }
            }
        }

    private fun hasIpv6Loopback(): Boolean =
        try {
            ServerSocket(0, 1, IPV6).close()
            true
        } catch (_: IOException) {
            false
        }

    /**
     * A socket on [::1] whose number nobody holds on 127.0.0.1. A number of the system's own choice may be held there by any other process, so
     * it is one that no system hands out by itself (Linux starts at 32,768, macOS and Windows at 49,152), and one that is held is passed over.
     */
    private fun heldOnIpv6WithIpv4Free(): ServerSocket {
        repeat(100) {
            val number = (12_000..32_000).random()
            try {
                ServerSocket(number, 1, IPV4).use { }
                return ServerSocket(number, 1, IPV6)
            } catch (_: BindException) {
                // Held by somebody: the next one.
            }
        }
        fail("no number was free on both loopbacks")
    }

    private companion object {
        val IPV4: InetAddress = InetAddress.getByName("127.0.0.1")
        val IPV6: InetAddress = InetAddress.getByName("::1")
    }

    @Test
    fun theOverlapProbesRunOnlyWhereTheKernelWouldLetTheOverlapThrough() {
        assertTrue(hostLetsReuseAddrOverlapListeners("Mac OS X"))
        assertTrue(hostLetsReuseAddrOverlapListeners("FreeBSD"))
        assertFalse(hostLetsReuseAddrOverlapListeners("Linux"))
        assertFalse(hostLetsReuseAddrOverlapListeners("Windows 11"))
    }
}
