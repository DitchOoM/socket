package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.PeerFamily
import kotlin.test.Test
import kotlin.test.assertTrue

/** `qnet`'s interface table on Kotlin/Native: getifaddrs with each interface's MTU. */
class InterfaceMtusNativeTests {
    /** Every host has a loopback interface that is up, and its MTU is at least the 1280 bytes IPv6 requires. */
    @Test
    fun theLoopbackInterfaceIsReadWithItsMtu() {
        val read = scanInterfaceMtus()
        val loopback = read.filter { it.reach == InterfaceReach.Loopback }
        assertTrue(loopback.isNotEmpty(), "no loopback address in ${read.size} read")
        assertTrue(loopback.all { it.mtu >= 1280 }, "loopback MTUs ${loopback.map { it.mtu }}")
        assertTrue(loopback.any { it.address.family == PeerFamily.V4 && it.address.lo == 0x7F00_0001L }, "127.0.0.1 is not among them")
    }
}
