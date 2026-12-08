package com.ditchoom.socket.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.DatagramReadResult
import com.ditchoom.buffer.flow.DatagramSendOptions
import com.ditchoom.buffer.flow.Ecn
import com.ditchoom.buffer.flow.EcnPreference
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The JVM half of `UdpConformanceTests`: the JVM NIO capability row (RFC §7.1, which Apple reports differently: it knows the received local address) and the interned send target (RFC §4), which names a JVM-only type. */
@OptIn(ExperimentalDatagramApi::class)
class UdpJvmConformanceTests {
    private fun jvmUdpTest(body: suspend () -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(20_000) { body() } }

    @Test
    fun capabilitiesMatchTheJvmNioCeiling() =
        jvmUdpTest {
            val socket = UdpSocket.bind("127.0.0.1", 0)
            val caps = socket.capabilities
            socket.close()
            // Send-side: IP_TOS (ECN + DSCP) and IP_DONTFRAGMENT are standard on JVM/Android NIO.
            assertTrue(caps.ecnSend, "IP_TOS should be supported")
            assertTrue(caps.dscpSend, "IP_TOS should be supported")
            assertTrue(caps.dontFragment, "IP_DONTFRAGMENT should be supported at the JDK-21 floor")
            // Receive-side ancillary data is unreachable through NIO — firmly absent (§7.1).
            assertFalse(caps.ecnReceive)
            assertFalse(caps.hopLimitReceive)
            assertFalse(caps.localAddressReceive)
            assertFalse(caps.sourceAddressSelect)
            // No unicast TTL option on NIO (only multicast TTL).
            assertFalse(caps.hopLimitSend)
            // Multicast is design-for/defer (§10.3).
            assertFalse(caps.multicast)
        }

    @Test
    fun controlPlaneDegradesToSentinelsWhenAbsent() =
        jvmUdpTest {
            val a = UdpSocket.bind("127.0.0.1", 0)
            val b = UdpSocket.bind("127.0.0.1", 0)
            // Send with a full control plane; NIO cannot report any of it on receive → sentinels.
            b.send(
                BufferFactory.Default.wrap("cp".encodeToByteArray()),
                to = a.localAddress,
                options = DatagramSendOptions(ecn = EcnPreference.Ect0, hopLimit = 55, fromLocal = b.localAddress),
            )
            val d = assertIs<DatagramReadResult.Received>(withTimeout(5_000) { a.receive() }).datagram
            assertEquals(Ecn.Unknown, d.ecn)
            assertFalse(d.hopLimit.isKnown)
            assertFalse(d.localAddress.isKnown)
            a.close()
            b.close()
        }

    @Test
    fun sendTargetOfManyDistinctPeersIsAFieldReadNotReconstruction() =
        runBlocking(Dispatchers.IO) {
            withTimeout(20_000) {
                // Resolved addresses own their InetSocketAddress, so extracting the send target is a field
                // read regardless of how many distinct destinations there are — no 1-entry cache needed.
                val a = UdpSocket.bind("127.0.0.1", 0)
                try {
                    val peers = (0 until 64).map { UdpSocket.resolve("127.0.0.1", 20_000 + it) }
                    // All extractions hit the InternedJvmSocketAddress fast path (no exception, no DNS).
                    peers.forEach { assertIs<InternedJvmSocketAddress>(it) }
                    // And sending to each distinct (unbound) peer is a non-throwing drop.
                    peers.forEach { a.send(BufferFactory.Default.wrap("x".encodeToByteArray()), to = it) }
                } finally {
                    runCatching { a.close() }
                }
            }
        }
}
