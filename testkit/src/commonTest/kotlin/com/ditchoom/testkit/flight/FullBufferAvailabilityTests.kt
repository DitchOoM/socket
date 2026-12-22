package com.ditchoom.testkit.flight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Windows' UDP statistics (`GetUdpStatisticsEx2`, `netstat -s -p udp`, the `UDPv4` performance counters) carry datagrams, no-port
 * and receive-error counts and no count of a datagram dropped because the socket's buffer was full: on 2026-12-21 "Receive Errors"
 * stayed at 0 while 2000 datagrams were counted received into a 4 KiB buffer. The counter file says so, not `+0`.
 */
class FullBufferAvailabilityTests {
    private fun fileOf(
        before: Map<String, Long>,
        after: Map<String, Long>,
    ): String {
        val now = TimeSource.Monotonic.markNow()
        return kernelCountersFile(Baseline.Taken(now, KernelCounters.Read(now, before)), KernelCounters.Read(now, after), "context")
    }

    @Test
    fun aHostWithNoFullBufferCounterSaysItIsNotAvailable() {
        val windows =
            fileOf(
                mapOf("UDP IPv4: Datagrams Received" to 10L, "UDP IPv4: Receive Errors" to 0L),
                mapOf("UDP IPv4: Datagrams Received" to 2010L, "UDP IPv4: Receive Errors" to 0L),
            )
        assertTrue("full socket buffer drops: not available on this host" in windows, windows)
    }

    @Test
    fun aHostWithTheCounterReportsItsDeltaAndNoSuchLine() {
        val linux =
            fileOf(
                mapOf("Udp: RcvbufErrors" to 1L, "Udp: InErrors" to 1L),
                mapOf("Udp: RcvbufErrors" to 1500L, "Udp: InErrors" to 1500L),
            )
        assertTrue("not available" !in linux, linux)
        assertEquals(1, Regex("Udp: RcvbufErrors: \\+1499 ").findAll(linux).count(), linux)
    }
}
