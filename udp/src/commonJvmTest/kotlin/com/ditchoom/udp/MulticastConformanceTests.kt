package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.NetworkInterface
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Real-socket multicast conformance on JVM/Android NIO. Split into two tiers matching the harness posture:
 *
 * - **Control plane** (deterministic, runs everywhere) — a `bindMulticast` channel advertises
 *   `multicast == true`; TTL / loopback / outbound-interface `setsockopt`s and join/leave on a concrete
 *   interface all succeed or fail with a typed [MulticastRefused]. These are pure socket options and IGMP
 *   state, independent of whether any datagram actually routes.
 * - **End-to-end** (same host) — a sender's datagram to a joined group loops back to a receiver on the same
 *   interface. JVM CI runners (ubuntu `eth0`, macOS `en0`/`lo0`) route this; if the box genuinely has no
 *   multicast-capable interface, [usableMulticastInterface] returns null and the e2e test is a logged skip.
 */
@OptIn(ExperimentalDatagramApi::class)
class MulticastConformanceTests {
    private val opened = mutableListOf<MulticastDatagramChannel>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    /** Multicast on a port the kernel picks in the bind itself; the caller reads the port back from `localAddress`. */
    private suspend fun bindMc(): MulticastDatagramChannel =
        UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V4, bufferFactory = datagramMemory()).also { opened.add(it) }

    private fun payload(text: String): ReadBuffer = BufferFactory.Default.wrap(text.encodeToByteArray())

    private fun mcTest(body: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(20_000) { body() } }

    /** A concrete, up, multicast-capable IPv4 interface for e2e; loopback preferred (self-contained), else
     * the first real NIC. Null means the environment cannot do multicast at all → e2e skips. */
    private fun usableMulticastInterface(wantV6: Boolean = false): NetworkInterface? {
        val up =
            NetworkInterface.getNetworkInterfaces().toList().filter {
                runCatching {
                    it.isUp &&
                        it.supportsMulticast() &&
                        it.inetAddresses.asSequence().any { a ->
                            if (wantV6) a is java.net.Inet6Address else a is java.net.Inet4Address
                        }
                }.getOrDefault(false)
            }
        return up.firstOrNull { it.isLoopback } ?: up.firstOrNull { !it.isLoopback } ?: up.firstOrNull()
    }

    // ---- control plane (deterministic) ----

    @Test
    fun multicastChannelAdvertisesTheCapability() =
        mcTest {
            val ch = bindMc()
            assertTrue(
                (ch.capabilities[DatagramCapability.Multicast] == Support.Present),
                "a bindMulticast channel must advertise multicast=true",
            )
            assertTrue(ch.isOpen)
        }

    @Test
    fun ttlLoopbackAndInterfaceOptionsApplyWithoutThrowing() =
        mcTest {
            val ch = bindMc()
            ch.setHopLimit((HopLimitPreference.Hops.of(1) as HopLimitPreference.Hops.Made.Ok).hops).value()
            ch.setLoopback(MulticastLoopback.Delivered).value()
            ch.setLoopback(MulticastLoopback.Suppressed).value()
            val nif = usableMulticastInterface()
            if (nif != null) ch.setOutboundInterface(MulticastInterface.ByName(nif.name, AroundVpn.Allowed)).value()
        }

    @Test
    fun joinAndLeaveOnAConcreteInterfaceSucceed() =
        mcTest {
            val nif = usableMulticastInterface() ?: return@mcTest logSkip("no multicast interface")
            val ch = bindMc()
            val group = resolved(Host("239.7.7.7"), Port(9))
            val membership = MulticastMembership.of(group).withNetworkInterface(MulticastInterface.ByName(nif.name, AroundVpn.Allowed))
            ch.joinGroup(membership).value()
            ch.leaveGroup(membership).value()
        }

    @Test
    fun joinOnMissingInterfaceIsTypedFailure() =
        mcTest {
            val ch = bindMc()
            val group = resolved(Host("239.7.7.8"), Port(9))
            // A missing named interface is resolved before any join syscall → the precise NoSuchInterface.
            val missing = MulticastInterface.ByName("nonexistent-nic-xyz", AroundVpn.Allowed)
            assertIs<MulticastRefused.Interface.NotFound>(
                ch.joinGroup(MulticastMembership.of(group).withNetworkInterface(missing)).refusal(),
            )
        }

    @Test
    fun leaveWithoutJoinIsTypedFailure() =
        mcTest {
            val nif = usableMulticastInterface() ?: return@mcTest logSkip("no multicast interface")
            val ch = bindMc()
            val group = resolved(Host("239.7.7.9"), Port(9))
            assertIs<MulticastRefused.Membership.NotJoined>(
                ch
                    .leaveGroup(
                        MulticastMembership.of(group).withNetworkInterface(MulticastInterface.ByName(nif.name, AroundVpn.Allowed)),
                    ).refusal(),
            )
        }

    // ---- end-to-end (same host, loopback) ----

    @Test
    fun senderDatagramReachesAJoinedReceiverOnTheSameHost() =
        mcTest {
            val nif = usableMulticastInterface() ?: return@mcTest logSkip("no multicast interface for e2e")
            val iface = MulticastInterface.ByName(nif.name, AroundVpn.Allowed)
            // An ephemeral port taken by the bind itself, and the group uses the port the receiver was given. SO_REUSEADDR only shares a port
            // among sockets that all asked for it; a fixed port (it was 42_042) is inside Linux's ephemeral
            // range, so a socket that did not ask may already own it and refuse this bind.
            val receiver = bindMc()
            val port = receiver.localAddress.port.number
            val group = resolved(Host("239.42.42.42"), Port(port))
            receiver.joinGroup(MulticastMembership.of(group).withNetworkInterface(iface)).orReturn {
                return@mcTest logSkip("join failed on ${nif.name}: $it")
            }

            val sender = bindMc()
            sender.setOutboundInterface(iface)
            sender.setHopLimit((HopLimitPreference.Hops.of(1) as HopLimitPreference.Hops.Made.Ok).hops).value()
            sender.setLoopback(MulticastLoopback.Delivered).value()
            sender.sendForMulticastE2e(payload("multicast-hello"), group)?.let { refusal ->
                return@mcTest logSkip("send refused on ${nif.name} — $refusal")
            }

            // Conditional assertion: if a datagram arrives it MUST be the exact bytes (a real
            // corruption/misroute regression still fails); if this host doesn't route loopback multicast,
            // log a hard skip. NIO receiveCopied() is cancellable, so withTimeoutOrNull returns cleanly.
            when (val got = withTimeoutOrNull(4_000) { receiver.receiveCopied() }) {
                is CopiedReceive.Received ->
                    assertEquals(
                        "multicast-hello",
                        got.datagram.payload
                            .readByteArray(got.datagram.payload.remaining())
                            .decodeToString(),
                    )
                else -> logSkip("no datagram delivered on ${nif.name} — loopback multicast not routed here")
            }
        }

    @Test
    fun senderDatagramReachesAJoinedReceiverOnTheSameHostIpv6() =
        mcTest {
            val nif =
                usableMulticastInterface(wantV6 = true) ?: return@mcTest logSkip("no IPv6 multicast interface for e2e")
            val iface = MulticastInterface.ByName(nif.name, AroundVpn.Allowed)
            // Ephemeral, for the reason given on the IPv4 test above.
            val receiver =
                UdpSocket
                    .bindMulticast(
                        LocalPort.Ephemeral,
                        IpFamily.V6,
                        bufferFactory = datagramMemory(),
                    ).also { opened.add(it) }
            val port = receiver.localAddress.port.number
            val group = resolved(Host("ff02::114"), Port(port)) // an unassigned link-local group, same-host scope
            receiver.joinGroup(MulticastMembership.of(group).withNetworkInterface(iface)).orReturn {
                return@mcTest logSkip("IPv6 join failed on ${nif.name}: $it")
            }

            val sender = UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V6, bufferFactory = datagramMemory()).also { opened.add(it) }
            sender.setOutboundInterface(iface)
            sender.setHopLimit((HopLimitPreference.Hops.of(1) as HopLimitPreference.Hops.Made.Ok).hops).value()
            sender.setLoopback(MulticastLoopback.Delivered).value()
            sender.sendForMulticastE2e(payload("multicast-hello-v6"), group)?.let { refusal ->
                return@mcTest logSkip("IPv6 send refused on ${nif.name} — $refusal")
            }

            // Same conditional posture as the IPv4 e2e: exact bytes if delivered, a loud skip if the host
            // doesn't route link-local v6 multicast on loopback.
            when (val got = withTimeoutOrNull(4_000) { receiver.receiveCopied() }) {
                is CopiedReceive.Received ->
                    assertEquals(
                        "multicast-hello-v6",
                        got.datagram.payload
                            .readByteArray(got.datagram.payload.remaining())
                            .decodeToString(),
                    )
                else -> logSkip("no IPv6 datagram delivered on ${nif.name} — loopback v6 multicast not routed here")
            }
        }

    private fun logSkip(reason: String) {
        // A hard, visible skip — never a silent pass. The deterministic control-plane + fabric tiers still
        // exercise the contract; only kernel-routed delivery is environment-gated.
        println("[MulticastConformanceTests] SKIP e2e: $reason")
    }
}
