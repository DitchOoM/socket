@file:OptIn(ExperimentalDatagramApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Real-socket multicast conformance for the native backends (Linux io_uring; Apple POSIX). Two tiers,
 * matching the harness posture:
 *
 * - **Control plane** (deterministic, both platforms) — a `bindMulticast` channel advertises
 *   `multicast == true`; TTL/loopback `setsockopt`s succeed; a bad TTL / missing interface fails with the
 *   typed [MulticastRefused] / [IllegalArgumentException]. None of these need a routable multicast path.
 * - **End-to-end** ([senderReachesJoinedReceiverOnSameHost]) — a datagram to a joined group loops back on
 *   the same host. Real kernel delivery is OS-gated: macOS **Local Network Privacy** denies an unattended
 *   `test.kexe` (the CI case; the prompt can't be answered), and a bare Linux container may have no
 *   multicast route. So this is a *conditional* assertion — if a datagram arrives it MUST be the exact bytes
 *   (a real corruption/misroute still fails), and if none arrives it is a loud skip, never a silent pass.
 *   The deterministic [com.ditchoom.udp.sim.MulticastFabric] oracle proves the semantics everywhere.
 */
@OptIn(ExperimentalDatagramApi::class)
class MulticastNativeConformanceTests {
    private val opened = mutableListOf<MulticastDatagramChannel>()

    private val isApple: Boolean =
        Platform.osFamily == OsFamily.MACOSX ||
            Platform.osFamily == OsFamily.IOS ||
            Platform.osFamily == OsFamily.TVOS ||
            Platform.osFamily == OsFamily.WATCHOS
    private val loopbackName: String = if (isApple) "lo0" else "lo"

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private suspend fun bindMc(
        port: Int,
        family: IpFamily = IpFamily.V4,
    ): MulticastDatagramChannel =
        UdpSocket
            .bindMulticast(
                if (port ==
                    0
                ) {
                    LocalPort.Ephemeral
                } else {
                    LocalPort.At(Port(port))
                },
                family,
            ).also { opened.add(it) }

    private fun payload(text: String): PlatformBuffer {
        val bytes = text.encodeToByteArray()
        val buf = BufferFactory.deterministic().allocate(bytes.size.bytes)
        buf.writeBytes(bytes)
        buf.resetForRead()
        return buf
    }

    private fun mcTest(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { body() } }

    // ---- control plane (deterministic) ----

    @Test
    fun multicastChannelAdvertisesTheCapability() =
        mcTest {
            val ch = bindMc(0)
            assertTrue(
                (ch.capabilities[DatagramCapability.Multicast] == Support.Present),
                "a bindMulticast channel must advertise multicast=true",
            )
            assertTrue(ch.isOpen)
        }

    @Test
    fun ttlAndLoopbackOptionsApplyWithoutThrowing() =
        mcTest {
            val ch = bindMc(0)
            ch.setHopLimit((HopLimitPreference.Hops.of(1) as HopLimitPreference.Hops.Made.Ok).hops).value()
            ch.setLoopback(MulticastLoopback.Delivered).value()
            ch.setLoopback(MulticastLoopback.Suppressed).value()
            ch.setOutboundInterface(MulticastInterface.Default).value()
        }

    @Test
    fun outOfRangeTtlIsRejected() =
        mcTest {
            val ch = bindMc(0)
            assertIs<HopLimitPreference.Hops.Made.OutOfRange>(HopLimitPreference.Hops.of(999))
        }

    @Test
    fun joinOnMissingInterfaceIsTypedFailure() =
        mcTest {
            val ch = bindMc(0)
            val group = resolved(Host("239.60.60.60"), Port(9))
            // A missing named interface is resolved (getifaddrs) before the join syscall → NoSuchInterface.
            val missing = MulticastInterface.ByName("nonexistent-nic-xyz", AroundVpn.Allowed)
            assertIs<MulticastRefused.Interface.NotFound>(
                ch.joinGroup(MulticastMembership.of(group).withNetworkInterface(missing)).refusal(),
            )
        }

    // ---- end-to-end (same host) ----

    @Test
    fun senderReachesJoinedReceiverOnSameHost() =
        mcTest {
            // Candidate interfaces in the order most likely to loop back here: Apple lo0 IS multicast-capable
            // (proven on Darwin), Linux lo usually is not, so the default routable NIC comes first there.
            val candidates =
                if (isApple) {
                    listOf(MulticastInterface.ByName(loopbackName, AroundVpn.Allowed), MulticastInterface.Default)
                } else {
                    listOf(MulticastInterface.Default, MulticastInterface.ByName(loopbackName, AroundVpn.Allowed))
                }
            var received: String? = null
            var port = 42_240
            for (iface in candidates) {
                received = receiveOnce(iface, port++)
                if (received != null) break
            }
            // If a datagram DID come back it MUST be the exact bytes — a real corruption/misroute regression
            // still fails here. If none arrived, the OS blocked it (macOS Local Network Privacy denies an
            // unattended test.kexe; a bare Linux container has no multicast route), so log a hard skip rather
            // than a silent pass. The deterministic MulticastFabric oracle still proves the semantics.
            if (received != null) {
                assertEquals("mc-native", received)
            } else {
                println(
                    "[MulticastNativeConformanceTests] SKIP e2e: no datagram delivered — multicast blocked by " +
                        "the OS (macOS Local Network Privacy / no routable interface). Semantics covered by " +
                        "MulticastFabricTests.",
                )
            }
        }

    @Test
    fun senderReachesJoinedReceiverOnSameHostIpv6() =
        mcTest {
            // Link-local IPv6 multicast on the same host: loopback first on Apple, the default NIC first on
            // Linux — mirroring the IPv4 candidate order.
            val candidates =
                if (isApple) {
                    listOf(MulticastInterface.ByName(loopbackName, AroundVpn.Allowed), MulticastInterface.Default)
                } else {
                    listOf(MulticastInterface.Default, MulticastInterface.ByName(loopbackName, AroundVpn.Allowed))
                }
            var received: String? = null
            var port = 42_260
            for (iface in candidates) {
                received = receiveOnce(iface, port++, groupHost = "ff02::114", family = IpFamily.V6)
                if (received != null) break
            }
            // Conditional, exactly like the IPv4 e2e: exact bytes if delivered, a loud skip otherwise.
            if (received != null) {
                assertEquals("mc-native", received)
            } else {
                println(
                    "[MulticastNativeConformanceTests] SKIP e2e (IPv6): no datagram delivered — v6 multicast " +
                        "blocked by the OS or no routable interface. Semantics covered by MulticastFabricTests.",
                )
            }
        }

    /**
     * One same-host group round-trip on [iface]:[port]; the decoded payload if it came back within a bounded
     * wait, else null. The receive runs in a child job whose completion we `await` (cancellable) — a parked
     * blocking `recvfrom` is NOT cancellable by `withTimeout`, so on non-delivery we [close] the receiver to
     * unblock it rather than relying on a timeout to abort the syscall (which would hang the whole test).
     */
    private suspend fun CoroutineScope.receiveOnce(
        iface: MulticastInterface,
        port: Int,
        groupHost: String = "239.58.58.58",
        family: IpFamily = IpFamily.V4,
    ): String? {
        val receiver = bindMc(port, family)
        val sender = bindMc(0, family)
        return try {
            val group = resolved(Host(groupHost), Port(port))
            receiver.joinGroup(MulticastMembership.of(group).withNetworkInterface(iface)).orReturn { return null }
            sender.setOutboundInterface(iface)
            sender.setLoopback(MulticastLoopback.Delivered).value()
            sender.setHopLimit((HopLimitPreference.Hops.of(1) as HopLimitPreference.Hops.Made.Ok).hops).value()
            val got = CompletableDeferred<String?>()
            val job =
                launch {
                    try {
                        val r = receiver.receiveCopied()
                        got.complete(
                            if (r is CopiedReceive.Received) {
                                r.datagram.payload
                                    .readByteArray(r.datagram.payload.remaining())
                                    .decodeToString()
                            } else {
                                null
                            },
                        )
                    } catch (_: Throwable) {
                        got.complete(null)
                    }
                }
            sender.sendForMulticastE2e(payload("mc-native"), group)?.let { refusal ->
                // Same "this host cannot do multicast" signal joinGroup yields above, arriving as a send
                // failure because the join succeeded and the transmit did not. Loud, then next candidate.
                println("[MulticastNativeConformanceTests] SKIP e2e on $iface: $refusal")
                receiver.close()
                job.cancel()
                return null
            }
            val text = withTimeoutOrNull(3_000) { got.await() }
            receiver.close() // unblock a still-parked recvfrom so the child job finishes
            job.cancel()
            text
        } finally {
            // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
            runCatching { receiver.close() }
            // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
            runCatching { sender.close() }
        }
    }
}
