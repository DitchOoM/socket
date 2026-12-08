package com.ditchoom.socket.testkit.flight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** macOS `netstat -s` reads, captured on macOS 27.2.1, where the parent line is the singular `datagram received`. */
class MacosDropCountersTests {
    private val udpBefore: String =
        "udp:\n" +
            "\t2308547654 datagram received\n" +
            "\t\t0 with incomplete header\n" +
            "\t\t0 with bad data length field\n" +
            "\t\t0 with bad checksum\n" +
            "\t\t12064 with no checksum\n" +
            "\t\t15655 checksummed in software\n" +
            "\t\t\t10302 datagrams (3050026 bytes) over IPv4\n" +
            "\t\t\t5353 datagrams (2223337 bytes) over IPv6\n" +
            "\t\t85643016 dropped due to no socket\n" +
            "\t\t460354 broadcast/multicast datagrams undelivered\n" +
            "\t\t83932 IPv6 multicast datagrams undelivered\n" +
            "\t\t0 time multicast source filter matched\n" +
            "\t\t178398722 dropped due to full socket buffers\n" +
            "\t\t0 not for hashed pcb\n" +
            "\t\t2044045562 delivered\n" +
            "\t2264321329 datagram output\n" +
            "\t\t1101691408 checksummed in software\n" +
            "\t\t\t1385727 datagrams (153116270 bytes) over IPv4\n" +
            "\t\t\t1100305681 datagrams (1359591788 bytes) over IPv6\n" +
            "\t67561471 duplicate IMCP packets for port unreachable suppressed\n" +
            "\t17997613 ICMP packets for port unreachable not suppressed\n"
    private val ipBefore: String =
        "ip:\n" +
            "\t2300723840 total packet received\n" +
            "\t\t9319 bad header checksums\n" +
            "\t\t75572672 headers (1512970420 bytes) checksummed in software\n" +
            "\t\t0 with size smaller than minimum\n" +
            "\t\t0 with data size < data length\n" +
            "\t\t334821 with data size > data length\n" +
            "\t\t\t0 packet forced to software checksum\n" +
            "\t\t0 with ip length > max ip packet size\n" +
            "\t\t0 with header length < data size\n" +
            "\t\t0 with data length < header length\n" +
            "\t\t0 with bad options\n" +
            "\t\t0 with incorrect version number\n" +
            "\t\t0 fragment received\n" +
            "\t\t\t0 dropped (dup or out of space)\n" +
            "\t\t\t0 dropped after timeout\n" +
            "\t\t\t0 reassembled ok\n" +
            "\t\t2234064108 packet for this host\n" +
            "\t\t518455 packets for unknown/unsupported protocol\n" +
            "\t\t64473121 packets forwarded (0 packet fast forwarded)\n" +
            "\t\t2 packets not forwardable\n" +
            "\t\t2177317 packets received for unknown multicast group\n" +
            "\t\t0 redirect sent\n" +
            "\t\t46074573 input packets not chained due to collision\n" +
            "\t\t2253821385 input packet processed in a chain\n" +
            "\t\t818536 input packets unable to chain\n" +
            "\t\t1013015859 input packet chains processed with length greater than 2\n" +
            "\t\t778212464 input packet chains processed with length greater than 4\n" +
            "\t\t0 input packet did not go through list processing path\n" +
            "\t\t281113 input packets that passed the weak ES interface address match\n" +
            "\t\t3 input packets with no interface address match\n" +
            "\t2222104800 packet sent from this host\n" +
            "\t\t0 packet sent with fabricated ip header\n" +
            "\t\t0 output packet dropped due to no bufs, etc.\n" +
            "\t\t2 output packets discarded due to no route\n" +
            "\t\t0 output datagram fragmented\n" +
            "\t\t0 fragment created\n" +
            "\t\t441 datagrams that can't be fragmented\n" +
            "\t\t0 tunneling packet that can't find gif\n" +
            "\t\t0 datagram with bad address in header\n" +
            "\t\t0 packet dropped due to no bufs for control data\n" +
            "\t\t0 packet dropped due to NECP policy\n" +
            "\t\t108120016 headers (2162713944 byte) checksummed in software\n" +
            "\t2 open raw IP sockets\n"

    private fun counters(
        udp: String,
        ip: String,
    ): Map<String, Long> = netstatCounters(udp) + netstatCounters(ip)

    private fun dropSection(
        before: Map<String, Long>,
        after: Map<String, Long>,
    ): String {
        val now = TimeSource.Monotonic.markNow()
        val file = kernelCountersFile(Baseline.Taken(now, KernelCounters.Read(now, before)), KernelCounters.Read(now, after), "context")
        return file.substringAfter("drop counters:\n").substringBefore("every other counter that moved:")
    }

    @Test
    fun aFullSocketBufferDropOnMacos27LandsUnderDropCounters() {
        val after =
            counters(
                udpBefore
                    .replace("178398722 dropped due to full socket buffers", "178400719 dropped due to full socket buffers")
                    .replace("2308547654 datagram received", "2308549322 datagram received"),
                ipBefore,
            )
        val drops = dropSection(counters(udpBefore, ipBefore), after).lines()
        assertTrue(
            "  udp: datagram received / dropped due to full socket buffers: +1997 (178398722 -> 178400719)" in drops,
            "drop counters: $drops",
        )
        assertEquals(1, drops.count { it.contains(": +") && !it.contains(": +0 ") }, "only the full-buffer counter moved")
    }

    @Test
    fun theOlderPluralWordingIsTheSameCounter() {
        assertEquals(DropCounter.FullSocketBuffer, DropCounter.of("udp: datagrams received / dropped due to full socket buffers"))
        assertEquals(DropCounter.FullSocketBuffer, DropCounter.of("udp: datagram received / dropped due to full socket buffers"))
    }

    @Test
    fun everyMacosDropLikeCounterIsClassifiedOnPurpose() {
        val expected =
            mapOf(
                "udp: datagram received / dropped due to full socket buffers" to DropCounter.FullSocketBuffer,
                "udp: datagram received / dropped due to no socket" to DropCounter.NoSocket,
                "udp: datagram received / with bad checksum" to DropCounter.BadChecksum,
                "udp: datagram received / with incomplete header" to DropCounter.IncompleteHeader,
                "udp: datagram received / with bad data length field" to DropCounter.BadLength,
                "udp: datagram received / not for hashed pcb" to DropCounter.NotForHashedPcb,
                "ip: packet sent from this host / output packet dropped due to no bufs, etc." to DropCounter.SendNoBuffers,
            )
        val present = counters(udpBefore, ipBefore)
        for ((name, kind) in expected) {
            assertEquals(kind, DropCounter.of(name), name)
        }
        val captured = present.keys.filter { DropCounter.of(it) != null }.toSet()
        assertEquals(expected.keys, captured, "what the captured macOS output classifies as a drop")
    }

    @Test
    fun countersThatAreNotDropsAreNotClassified() {
        assertNull(DropCounter.of("udp: datagram received / with no checksum"))
        assertNull(DropCounter.of("udp: datagram received / delivered"))
        assertNull(DropCounter.of("udp: broadcast/multicast datagrams undelivered"))
    }
}
