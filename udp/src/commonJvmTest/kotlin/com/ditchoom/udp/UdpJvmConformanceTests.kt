package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.SourceAddress
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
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

    /** The JDK's feature number. `Runtime.version()` says it too, but this file also compiles against android.jar, which has no such method. */
    private val jdkFeature: Int
        get() =
            System
                .getProperty("java.specification.version")
                .removePrefix("1.")
                .substringBefore('.')
                .toInt()

    @Test
    fun capabilitiesMatchTheJvmNioCeiling() =
        jvmUdpTest {
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
            val caps = socket.capabilities
            socket.close()
            // Send-side: IP_TOS (ECN + DSCP) is standard on JVM/Android NIO; IP_DONTFRAGMENT is jdk.net's (JDK 19+), which ART's
            // libcore has not got, so the capability is reported as absent there rather than claimed.
            assertTrue((caps[DatagramCapability.EcnSend] == Support.Present), "IP_TOS should be supported")
            assertTrue((caps[DatagramCapability.DscpSend] == Support.Present), "IP_TOS should be supported")
            // jdk.net.ExtendedSocketOptions.IP_DONTFRAGMENT arrived in JDK 19, so a JDK 17 launcher (the base classes' target) has none either.
            assertEquals(
                !onAndroidRuntime && jdkFeature >= 19,
                (caps[DatagramCapability.DontFragment] == Support.Present),
                "IP_DONTFRAGMENT is supported from JDK 19 and absent on ART",
            )
            // Receive-side ancillary data is unreachable through NIO — firmly absent (§7.1).
            assertFalse((caps[DatagramCapability.EcnReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.HopLimitReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.LocalAddressReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.SourceAddressSelect] == Support.Present))
            // No unicast TTL option on NIO (only multicast TTL).
            assertFalse((caps[DatagramCapability.HopLimitSend] == Support.Present))
            // Multicast is design-for/defer (§10.3).
            assertFalse((caps[DatagramCapability.Multicast] == Support.Present))
        }

    @Test
    fun controlPlaneDegradesToSentinelsWhenAbsent() =
        jvmUdpTest {
            val a = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
            val b = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
            // Send with a full control plane; NIO cannot report any of it on receive → sentinels.
            b.send(
                a.localAddress,
                BufferFactory.Default.wrap("cp".encodeToByteArray()),
                options =
                    DatagramSendOptions.Default
                        .withEcn(
                            EcnPreference.Ect0,
                        ).withHopLimit((HopLimitPreference.Hops.of(55) as HopLimitPreference.Hops.Made.Ok).hops)
                        .withSource(SourceAddress.From(b.localAddress)),
            )
            val d = assertIs<CopiedReceive.Received>(withTimeout(5_000) { a.receiveCopied() }).datagram
            assertEquals(Ecn.Unknown, d.ecn)
            assertEquals(HopLimit.Unknown, d.hopLimit)
            assertFalse(d.localAddress.fold({ true }, { false }))
            a.close()
            b.close()
        }

    @Test
    fun sendTargetOfManyDistinctPeersIsAFieldReadNotReconstruction() =
        runBlocking(Dispatchers.IO) {
            withTimeout(20_000) {
                // Resolved addresses own their InetSocketAddress, so extracting the send target is a field
                // read regardless of how many distinct destinations there are — no 1-entry cache needed.
                val a = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
                try {
                    val peers = (0 until 64).map { resolved(Host("127.0.0.1"), Port(20_000 + it)) }
                    // All extractions hit the InternedJvmSocketAddress fast path (no exception, no DNS).
                    peers.forEach { assertIs<InternedJvmSocketAddress>(it) }
                    // And sending to each distinct (unbound) peer is a non-throwing drop.
                    peers.forEach { a.send(it, BufferFactory.Default.wrap("x".encodeToByteArray())) }
                } finally {
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { a.close() }
                }
            }
        }
}
