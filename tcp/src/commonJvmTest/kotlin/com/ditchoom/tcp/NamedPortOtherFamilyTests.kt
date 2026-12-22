package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.tcp.internal.nio.util.hostLetsReuseAddrOverlapListeners
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A named port is free on an address when nothing overlapping it holds the number. A listener on IPv6 loopback does not overlap
 * IPv4 loopback, so a server may take `127.0.0.1:P` while another holds `[::1]:P` (every real kernel allows it, and a service
 * and its IPv6 twin routinely share a number).
 */
class NamedPortOtherFamilyTests {
    @Test
    fun aNamedIPv4LoopbackPortIsBoundWhileTheSameNumberIsHeldOnIPv6Loopback() =
        runBlocking {
            val held =
                try {
                    ServerSocket(0, 1, InetAddress.getByName("::1"))
                } catch (e: java.io.IOException) {
                    println(
                        "SKIPPED aNamedIPv4LoopbackPortIsBoundWhileTheSameNumberIsHeldOnIPv6Loopback: this host has no IPv6 loopback ($e)",
                    )
                    return@runBlocking
                }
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

    @Test
    fun theOverlapProbesRunOnlyWhereTheKernelWouldLetTheOverlapThrough() {
        assertTrue(hostLetsReuseAddrOverlapListeners("Mac OS X"))
        assertTrue(hostLetsReuseAddrOverlapListeners("FreeBSD"))
        assertFalse(hostLetsReuseAddrOverlapListeners("Linux"))
        assertFalse(hostLetsReuseAddrOverlapListeners("Windows 11"))
    }
}
