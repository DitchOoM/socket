package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.runBlocking
import platform.linux.RLIMIT_NOFILE
import platform.linux.getrlimit
import platform.linux.rlimit
import platform.linux.setrlimit
import platform.posix.EMFILE
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * `SO_REUSEADDR` must stay **multicast-only** on Linux (see `UdpSocket.setReuseAddr`).
 *
 * Regression guard for the linuxX64 `:http3` handshake stall in release run `30954202211`: the
 * option was being set on every unicast socket (`bind()` and `connect()`), and on Linux — unlike Darwin —
 * that relaxes the kernel's duplicate-bind check. Two sockets could then hold one port with the *later*
 * binder receiving the traffic, and `bind(port = 0)` would re-hand out a live ephemeral port. A QUIC
 * server that loses its port that way never sees the client's Initial, so the client observes total
 * silence and dies at its idle timeout.
 *
 * These assert the kernel-visible behaviour (is the port actually exclusive?), not the setsockopt call,
 * so they stay honest if the implementation is refactored.
 */
@OptIn(ExperimentalDatagramApi::class, ExperimentalForeignApi::class)
class LinuxUdpBindConformanceTests {
    private val opened = mutableListOf<Datagrams>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private suspend fun bind(port: Int = 0): AnyPeerDatagramChannel =
        UdpSocket
            .bind(
                BindTo.at(
                    IpAddress("127.0.0.1"),
                    if (port ==
                        0
                    ) {
                        LocalPort.Ephemeral
                    } else {
                        LocalPort.At(Port(port))
                    },
                ),
            ).also { opened.add(it) }

    @Test
    fun unicastBind_holdsItsPortExclusively() =
        runBlocking {
            val first = bind()
            val port = first.localAddress.port.number
            // The kernel's duplicate-bind check must still apply: without it the second socket wins the
            // traffic and `first` silently receives nothing for the rest of its life.
            assertFails("a second unicast bind to :$port must be refused (SO_REUSEADDR must not be set)") {
                runBlocking { bind(port) }
            }
            Unit
        }

    @Test
    fun aBindWithNoDescriptorLeftIsTyped() =
        memScoped {
            val limit = alloc<rlimit>()
            check(getrlimit(RLIMIT_NOFILE.convert(), limit.ptr) == 0)
            val before = limit.rlim_cur
            // Below every descriptor that is open: the next one the process asks for is past the limit.
            limit.rlim_cur = 0u
            check(setrlimit(RLIMIT_NOFILE.convert(), limit.ptr) == 0)
            val (bound, group) =
                try {
                    runBlocking {
                        assertFailsWith<UdpBindException> { bind() } to
                            assertFailsWith<UdpBindException> { UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V4) }
                    }
                } finally {
                    limit.rlim_cur = before
                    check(setrlimit(RLIMIT_NOFILE.convert(), limit.ptr) == 0)
                }
            assertEquals(EMFILE, assertIs<UdpBindError.SocketUnavailable>(bound.error).errno)
            assertEquals(EMFILE, assertIs<UdpBindError.SocketUnavailable>(group.error).errno)
        }

    @Test
    fun ephemeralPorts_areNeverHandedOutTwice() =
        runBlocking {
            // With SO_REUSEADDR set this collided in 5/5 runs, usually inside the first few hundred binds;
            // without it, 0/5. 400 keeps the test quick while staying well inside the observed hit range.
            val seen = mutableSetOf<Int>()
            repeat(400) {
                val port = bind().localAddress.port.number
                assertEquals(true, seen.add(port), "bind(port = 0) handed out an already-live ephemeral port: $port")
            }
        }

    @Test
    fun multicastBind_stillSharesItsPort() =
        runBlocking {
            // The other side of the contract: several multicast receivers on one host DO share the group
            // port, so the fix must not have stripped SO_REUSEADDR from the multicast path.
            val first = UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V4)
            opened.add(first)
            val port = first.localAddress.port.number
            val second = UdpSocket.bindMulticast(LocalPort.At(Port(port)), IpFamily.V4)
            opened.add(second)
            assertEquals(port, second.localAddress.port.number, "multicast listeners must still be able to share a port")
        }
}
