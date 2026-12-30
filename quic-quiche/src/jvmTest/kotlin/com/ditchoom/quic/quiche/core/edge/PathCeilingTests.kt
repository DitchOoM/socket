package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.udp.InterfaceMtu
import com.ditchoom.quic.quiche.core.udp.InterfaceReach
import com.ditchoom.quic.quiche.core.udp.scanInterfaceMtus
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.transport.tls.ApplicationProtocol
import org.junit.Assume
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A path's datagram ceiling: its interface's MTU less 28 bytes of IPv4 and UDP headers or 48 of IPv6 and UDP, at most
 * the 9000 the core receives; which interface a local address is on; and what an endpoint advertises from it.
 */
class PathCeilingTests {
    @Test
    fun theCeilingIsTheMtuLessTheHeadersOfItsFamily() {
        assertEquals(1472, payload(ceilingOf(1500, PeerFamily.V4)))
        assertEquals(1452, payload(ceilingOf(1500, PeerFamily.V6)))
        assertEquals(8972, payload(ceilingOf(9000, PeerFamily.V4)))
        assertEquals(8952, payload(ceilingOf(9000, PeerFamily.V6)))
        assertEquals(1252, payload(ceilingOf(1280, PeerFamily.V4)))
    }

    @Test
    fun aCeilingIsAtMostWhatTheCoreReceives() {
        assertEquals(9000, payload(ceilingOf(16384, PeerFamily.V4)), "macOS loopback")
        assertEquals(9000, payload(ceilingOf(65536, PeerFamily.V6)), "Linux loopback")
        assertEquals(9000, payload(ceilingOf(9028, PeerFamily.V4)))
        assertEquals(8999, payload(ceilingOf(9027, PeerFamily.V4)))
    }

    @Test
    fun anMtuNoPayloadFitsIsUnknown() {
        assertIs<PathCeiling.Unknown>(ceilingOf(-1, PeerFamily.V4), "Windows reports its loopback's MTU as -1")
        assertIs<PathCeiling.Unknown>(ceilingOf(28, PeerFamily.V4))
        assertIs<PathCeiling.Unknown>(ceilingOf(48, PeerFamily.V6))
    }

    @Test
    fun aLocalAddressHasItsInterfacesCeilingAndAWildcardTheLargestOfItsFamilyThatLeavesTheHost() {
        val mtus = HostMtus { TABLE }
        assertEquals(1472, payload(mtus.ceilingOf(key("192.168.1.10"))), "Wi-Fi")
        assertEquals(8972, payload(mtus.ceilingOf(key("10.0.0.2"))), "the jumbo LAN")
        assertEquals(9000, payload(mtus.ceilingOf(key("127.0.0.1"))), "loopback")
        assertEquals(1452, payload(mtus.ceilingOf(key("fe80::1"))), "IPv6 on Wi-Fi")
        assertEquals(8972, payload(mtus.ceilingOf(key("0.0.0.0"))), "an IPv4 wildcard: the jumbo LAN")
        assertEquals(1452, payload(mtus.ceilingOf(key("::"))), "an IPv6 wildcard: Wi-Fi")
        val loopbackOnly = HostMtus { TABLE.filter { it.reach == InterfaceReach.Loopback } }
        assertEquals(9000, payload(loopbackOnly.ceilingOf(key("0.0.0.0"))), "a wildcard on a host with only loopback")
        assertEquals(8972, payload(mtus.ceilingOf(PeerKey.v6(0, 0L, 0xFFFF_0A00_0002L))), "an IPv4-mapped address is its IPv4 address")
    }

    @Test
    fun beforeASocketTheEstimateIsLoopbacksForALoopbackPeerAndTheLargestLeavingTheHostOtherwise() {
        val mtus = HostMtus { TABLE }
        assertEquals(9000, payload(mtus.estimateFor(key("127.0.0.1"))))
        assertEquals(9000, payload(mtus.estimateFor(key("::1"))))
        assertEquals(8972, payload(mtus.estimateFor(key("203.0.113.7"))), "the jumbo LAN leaves the host")
        assertEquals(1452, payload(mtus.estimateFor(key("2001:db8::7"))), "only Wi-Fi has IPv6")
    }

    @Test
    fun aClientWhoseSocketReportsNoAddressHasItsPeersEstimate() {
        val mtus = HostMtus { TABLE }
        assertEquals(1472, payload(mtus.clientCeiling(key("192.168.1.10"), key("203.0.113.7"))), "its own interface's")
        assertEquals(8972, payload(mtus.clientCeiling(key("0.0.0.0"), key("203.0.113.7"))), "unbound: the largest leaving the host")
        assertEquals(9000, payload(mtus.clientCeiling(key("0.0.0.0"), key("127.0.0.1"))), "unbound to loopback: loopback's")
    }

    @Test
    fun anAddressTheTableLacksIsReadAgainOnceAndIsUnknownIfStillAbsent() {
        var scans = 0
        val mtus = HostMtus { scans++.let { TABLE } }
        mtus.ceilingOf(key("10.0.0.2"))
        assertEquals(1, scans, "read once")
        assertIs<PathCeiling.Unknown>(mtus.ceilingOf(key("172.16.0.9")))
        assertEquals(2, scans, "read again for the address it lacked")
        mtus.ceilingOf(key("10.0.0.2"))
        assertEquals(2, scans, "a known address reads nothing")
    }

    @Test
    fun anEndpointAdvertisesTheCeilingOnlyWhenItProbesAndTheCeilingExceedsAnEthernetFrame() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
        val jumbo = PathCeiling.Known(8972)
        assertEquals(8972, advertised(options.ceilingOn(DatagramSize.Probed, jumbo, DatagramClass.Jumbo)))
        assertIs<ReceiveCeiling.OfOptions>(options.ceilingOn(DatagramSize.Configured, jumbo, DatagramClass.Jumbo), "configured")
        assertIs<ReceiveCeiling.OfOptions>(options.ceilingOn(DatagramSize.Probed, PathCeiling.Known(1472), DatagramClass.Jumbo), "1500 MTU")
        assertIs<ReceiveCeiling.OfOptions>(options.ceilingOn(DatagramSize.Probed, PathCeiling.Unknown, DatagramClass.Jumbo), "unknown")
        assertIs<ReceiveCeiling.OfOptions>(
            options.ceilingOn(DatagramSize.Probed, jumbo, DatagramClass.Standard),
            "loops whose buffers hold 1500 bytes",
        )
        assertIs<ReceiveCeiling.OfOptions>(
            options.withMaxUdpPayloadSize(9000.bytes).ceilingOn(DatagramSize.Probed, jumbo, DatagramClass.Jumbo),
            "options larger than the ceiling",
        )
    }

    @Test
    fun theBuffersHoldWhatTheEndpointAdvertises() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
        assertEquals(DatagramClass.Jumbo, options.datagramsOn(DatagramSize.Probed, PathCeiling.Known(8972)))
        assertEquals(DatagramClass.Standard, options.datagramsOn(DatagramSize.Probed, PathCeiling.Known(1472)))
        assertEquals(DatagramClass.Standard, options.datagramsOn(DatagramSize.Configured, PathCeiling.Known(8972)))
        assertEquals(
            DatagramClass.Jumbo,
            options.withMaxUdpPayloadSize(4000.bytes).datagramsOn(DatagramSize.Configured, PathCeiling.Unknown),
        )
    }

    @Test
    fun theJdkTableHasTheLoopbackInterface() {
        val windows = System.getProperty("os.name").startsWith("Windows")
        Assume.assumeFalse("Windows reports no MTU for its loopback (the JDK answers -1)", windows)
        val loopback = scanInterfaceMtus().filter { it.reach == InterfaceReach.Loopback }
        assertTrue(loopback.isNotEmpty() && loopback.all { it.mtu >= 1280 }, "loopback MTUs ${loopback.map { it.mtu }}")
    }

    private fun payload(ceiling: PathCeiling): Int = assertIs<PathCeiling.Known>(ceiling).payload

    private fun advertised(ceiling: ReceiveCeiling): Int = assertIs<ReceiveCeiling.OfPath>(ceiling).payload

    private companion object {
        fun key(host: String): PeerKey = InetSocketAddress(InetAddress.getByName(host), 0).toPeerKey()

        val TABLE =
            listOf(
                InterfaceMtu(key("127.0.0.1"), 16384, InterfaceReach.Loopback),
                InterfaceMtu(key("::1"), 16384, InterfaceReach.Loopback),
                InterfaceMtu(key("192.168.1.10"), 1500, InterfaceReach.LeavesHost),
                InterfaceMtu(key("fe80::1"), 1500, InterfaceReach.LeavesHost),
                InterfaceMtu(key("10.0.0.2"), 9000, InterfaceReach.LeavesHost),
            )
    }
}
