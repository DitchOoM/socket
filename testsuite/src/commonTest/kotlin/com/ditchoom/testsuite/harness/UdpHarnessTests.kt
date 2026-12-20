@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.testsuite.harness

import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.OnePeerDatagramChannel
import com.ditchoom.udp.DatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Tier-C validation of the UDP harness (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §5, P1): drives the real
 * `udp-echo` + `udp-toxi` sidecars through the public [NetworkHarnessScope.udpEcho] / [impairedUdp]
 * accessors and `:udp`'s `UdpSocket`, over the wire — the on-the-wire twin of the deterministic
 * in-process `ImpairedDatagramPipe` (Tier-A) tests in `:udp`.
 *
 * commonTest of this module, which builds jvm/android/linux/apple-mac and has `:udp` on every one: each target
 * reaches the Docker stack (or prints its skip) the same way, and runs under the `harnessUp` window on dev Macs
 * (Docker Desktop) and Linux CI — exactly where Tier-C is meant to run (§9).
 *
 * **Skip-on-unreachable, never flaky-fail:** every body runs inside [withNetworkHarness], so with the
 * docker stack down each test is a clean printed skip, not a failure. Assertions inside the block are
 * real (they propagate). The runTest wrapper returns `Unit` (Node-style promise on JS), so JUnit's `void`-method
 * contract is met.
 */
class UdpHarnessTests {
    private suspend fun OnePeerDatagramChannel.sendText(text: String) {
        send(BufferFactory.Default.wrap(text.encodeToByteArray()))
    }

    private suspend fun Datagrams.recvText(timeoutMs: Long): String {
        val received = withTimeout(timeoutMs) { receiveCopied() } as CopiedReceive.Received
        val payload = received.datagram.payload
        return payload.readByteArray(payload.remaining()).decodeToString()
    }

    /** Receive up to [expected] datagrams within [budgetMs]; returns however many actually arrived. */
    private suspend fun Datagrams.collect(
        expected: Int,
        budgetMs: Long,
    ): List<String> {
        val out = mutableListOf<String>()
        withTimeoutOrNull(budgetMs) {
            while (out.size < expected) {
                val received = receiveCopied() as CopiedReceive.Received
                val payload = received.datagram.payload
                out += payload.readByteArray(payload.remaining()).decodeToString()
            }
        }
        return out
    }

    @Test
    fun udpEcho_roundTripsADatagram() =
        recordedTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withNetworkHarness {
                    val endpoint = udpEcho()
                    val channel = UdpSocket.connect(Dial.HostPort(Host(endpoint.host), Port(endpoint.port)))
                    try {
                        channel.sendText("hello-udp")
                        assertEquals("hello-udp", channel.recvText(5_000))
                    } finally {
                        channel.close()
                    }
                }
            }
        }

    @Test
    fun impairedUdp_cleanScheduleForwardsBothWays() =
        recordedTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withNetworkHarness {
                    impairedUdp(FaultSchedule.CLEAN) { relay ->
                        val channel = UdpSocket.connect(Dial.HostPort(Host(relay.host), Port(relay.port)))
                        try {
                            channel.sendText("ping")
                            assertEquals("ping", channel.recvText(5_000))
                        } finally {
                            channel.close()
                        }
                    }
                }
            }
        }

    @Test
    fun impairedUdp_dropsTheSelectedDatagram() =
        recordedTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withNetworkHarness {
                    // The relay drops the 1st (0-based) client→server datagram; the echo never sees "m1", so
                    // it can never echo back. The other three cross cleanly.
                    impairedUdp(FaultSchedule { drop(nth = 1) }) { relay ->
                        val channel = UdpSocket.connect(Dial.HostPort(Host(relay.host), Port(relay.port)))
                        try {
                            // 30 ms spacing keeps the send order (and thus the unit indices) unambiguous over
                            // loopback, which does not reorder.
                            for (m in listOf("m0", "m1", "m2", "m3")) {
                                channel.sendText(m)
                                delay(30)
                            }
                            val got = channel.collect(expected = 3, budgetMs = 4_000)
                            assertFalse("m1" in got, "the dropped datagram must never echo back; got=$got")
                            assertTrue(got.isNotEmpty(), "non-dropped datagrams should still echo back; got=$got")
                        } finally {
                            channel.close()
                        }
                    }
                }
            }
        }
}
