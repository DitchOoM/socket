package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.StandardProtocolFamily
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import java.nio.channels.DatagramChannel as NioChannel

/**
 * #457: the JVM/Android backend mapped every `IOException` a send threw onto
 * [DatagramSendError.Transport], so [DatagramSendError.Unreachable] — the one member that means "this
 * path is gone", and the one a migration trigger or an ICE agent branches on — could not be constructed
 * on the JVM at all. A trigger wired to it looked correct and could never fire.
 *
 * These drive the production classifier ([jvmSendErrorOf], which the send path calls on every IOException) with exactly
 * what the JDK's natives throw. The types and `strerror` phrases are not invented: each is either
 * measured on JDK 21.0.9 / macOS 26.6.2 (the probe and its output are in PR #457's description) or read
 * off jdk21u `jdk-21.0.9-ga` and AOSP libcore `android-14.0.0_r1`, with the producing line cited in
 * [jvmSendErrorOf]'s KDoc. Every mapped case here reported `Transport` before the fix.
 *
 * Through a stub writer rather than a socket because the *host's route table*, not this library, decides
 * whether a destination is unroutable: measured today, this Mac forwarded `240.0.0.1`, `192.0.2.1`,
 * `2001:db8::1` and unscoped `fe80::1` up its default route and threw nothing at all, connected or not.
 * The conditions a host can be made to produce on demand — including a genuinely unroutable one, a
 * socket bound to the v6 loopback — are exercised on a real channel in [JvmSendErrorRealSocketTests].
 */
class JvmSendErrorMappingTests {
    private fun report(
        thrown: IOException,
        size: Int = 64,
    ): DatagramSendError = jvmSendErrorOf(thrown, attempted = size.bytes, limit = 65507.bytes)

    // --- Unreachable: the member #457 is about ---------------------------------------------------

    /** `send0` path, `EHOSTUNREACH`: `Net.c handleSocketErrorWithMessage` names a dedicated type. */
    @Test
    fun noRouteToHostException_reportsUnreachable() {
        val error = assertIs<DatagramSendError.Unreachable>(report(NoRouteToHostException("No route to host")))
        assertEquals(ERRNO_NOT_SURFACED, error.errno, "NIO never exposes the errno; the member must not invent one")
    }

    /** `send0` path, `ENETUNREACH`: `Net.c`'s default arm, a `SocketException` whose message is `strerror`. */
    @Test
    fun socketExceptionNetworkIsUnreachable_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(SocketException("Network is unreachable")))
    }

    /**
     * `write0` path (a connected channel), `ENETUNREACH`: `IOUtil.c convertReturnVal` throws a **bare**
     * `IOException` whose only content is the `strerror` text. Linux renders this errno "Network is
     * unreachable"; Darwin renders the same condition `EHOSTUNREACH` (next test). No type carries
     * either on this path.
     */
    @Test
    fun bareIOExceptionNetworkIsUnreachable_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(IOException("Network is unreachable")))
    }

    /**
     * `write0` path, `EHOSTUNREACH`: **measured** as `java.io.IOException("No route to host")` for a
     * connected write from a socket bound to `::1` to `2001:db8::1`. The same errno is
     * `NoRouteToHostException` on the unconnected path and has no dedicated type here — which is why
     * #457's "types only, no string matching" shape could not reach the connected case, and the
     * connected case is the one a QUIC connection is in. [JvmSendErrorRealSocketTests] drives the real
     * socket that produces it.
     */
    @Test
    fun bareIOExceptionNoRouteToHost_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(IOException("No route to host")))
    }

    /** `ENETDOWN`: the interface itself went away — the Android handoff case #457 names. */
    @Test
    fun networkIsDown_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(SocketException("Network is down")))
        assertIs<DatagramSendError.Unreachable>(report(IOException("Network is down")))
    }

    /** `EHOSTDOWN`: the next hop stopped answering neighbour discovery. */
    @Test
    fun hostIsDown_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(SocketException("Host is down")))
    }

    /** `EAFNOSUPPORT`: Darwin says "…by protocol family", glibc and bionic say "…by protocol". */
    @Test
    fun addressFamilyNotSupported_reportsUnreachable_onBothPhrasings() {
        assertIs<DatagramSendError.Unreachable>(report(SocketException("Address family not supported by protocol family")))
        assertIs<DatagramSendError.Unreachable>(report(SocketException("Address family not supported by protocol")))
    }

    /**
     * Android's `IoBridge`/`ErrnoException` phrasing wraps the same `strerror` text in
     * `"<call> failed: <ERRNO> (<text>)"`. NIO does not take that path today (see [jvmSendErrorOf]),
     * but the match is a `contains` so a device that ever does lands on the same member.
     */
    @Test
    fun androidErrnoExceptionPhrasing_reportsUnreachable() {
        assertIs<DatagramSendError.Unreachable>(report(SocketException("sendto failed: ENETUNREACH (Network is unreachable)")))
        assertIs<DatagramSendError.Unreachable>(report(SocketException("sendto failed: EHOSTUNREACH (No route to host)")))
    }

    // --- the other members the JDK can name -------------------------------------------------------

    /** `ECONNREFUSED` on both native paths: an ICMP port unreachable came back for an earlier datagram. */
    @Test
    fun portUnreachableException_reportsPortUnreachable() {
        assertIs<DatagramSendError.PortUnreachable>(report(PortUnreachableException()))
    }

    /** `EMSGSIZE` below the parity guard (an interface MTU with DF set, a small `SO_SNDBUF` on Linux). */
    @Test
    fun messageTooLong_reportsTooLarge_withTheAttemptedSize() {
        val onSend = assertIs<DatagramSendError.TooLarge>(report(SocketException("Message too long"), size = 1500))
        assertEquals(1500.bytes, onSend.attempted)
        assertEquals(65507.bytes, onSend.limit, "the advertised ceiling, as sendErrnoToError reports it")
        assertIs<DatagramSendError.TooLarge>(report(IOException("Message too long"), size = 1500))
    }

    /** `ENOBUFS`: Darwin's "the interface queue is full right now" — transient, as on K/N. */
    @Test
    fun noBufferSpaceAvailable_reportsWouldBlock() {
        assertIs<DatagramSendError.WouldBlock>(report(SocketException("No buffer space available")))
        assertIs<DatagramSendError.WouldBlock>(report(IOException("No buffer space available")))
        assertIs<DatagramSendError.WouldBlock>(report(SocketException("Cannot allocate memory")))
    }

    /**
     * `EACCES`: measured as `BindException("Permission denied")` on the unconnected path — the JDK's
     * `Net.c` files `EACCES` under `BindException` even for a send — and a bare `IOException` on the
     * connected one, both for a `255.255.255.255` destination without `SO_BROADCAST`. **Android differs**:
     * libcore's `handleSocketErrorWithDefault` has no `EACCES` case, so the same condition arrives as a
     * plain `SocketException`. All three are one member.
     */
    @Test
    fun permissionDenied_reportsBroadcastRefused_onAllThreeCarriers() {
        assertIs<DatagramSendError.BroadcastRefused>(report(BindException("Permission denied")))
        assertIs<DatagramSendError.BroadcastRefused>(report(IOException("Permission denied")))
        // Android: libcore Net.c:823-853 has no EACCES arm, so it falls to the SocketException default.
        assertIs<DatagramSendError.BroadcastRefused>(report(SocketException("Permission denied")))
    }

    /**
     * `EPERM`: a packet filter dropped the datagram on its way out. Android's local-network protection
     * answers a connected channel's write with a bare `IOException("Operation not permitted")`.
     */
    @Test
    fun aSendAPacketFilterRefusesIsNotPermitted() {
        assertEquals(DatagramSendError.NotPermitted(ERRNO_NOT_SURFACED), report(IOException("Operation not permitted")))
        assertEquals(DatagramSendError.NotPermitted(ERRNO_NOT_SURFACED), report(SocketException("Operation not permitted")))
    }

    // --- what stays Transport, and why -----------------------------------------------------------

    /** A close racing the send keeps the JDK's own type as the detail; there is no closed member. */
    @Test
    fun closedChannelException_staysTransport_carryingTheJdkType() {
        val closed = ClosedChannelException()
        assertSame(closed, assertIs<DatagramSendError.Transport>(report(closed)).cause)
        val async = AsynchronousCloseException()
        assertSame(async, assertIs<DatagramSendError.Transport>(report(async)).cause)
    }

    /** Anything the mapping does not recognize keeps the exception, never a phrase guessed at. */
    @Test
    fun unrecognizedFailure_staysTransport_withTheCause() {
        val portZero = SocketException("Can't send to port 0")
        assertSame(portZero, assertIs<DatagramSendError.Transport>(report(portZero)).cause)
        // EADDRNOTAVAIL: the bound source cannot reach the destination. Measured on this Mac for a
        // socket bound to 127.0.0.1 sending off-host; K/N reports it as OsError, so it stays raw here.
        val notAvail = BindException("Can't assign requested address")
        assertSame(notAvail, assertIs<DatagramSendError.Transport>(report(notAvail)).cause)
        val bare = IOException("nope")
        assertSame(bare, assertIs<DatagramSendError.Transport>(report(bare)).cause)
        val noMessage = IOException()
        assertSame(noMessage, assertIs<DatagramSendError.Transport>(report(noMessage)).cause)
    }
}

/**
 * The same mapping reached through a real NIO channel, for the conditions loopback can produce on
 * demand. See [JvmSendErrorMappingTests] for why the routing-dependent members are driven through a
 * stub: a host's route table, not this library, decides whether `240.0.0.1` is unreachable today.
 */
@OptIn(ExperimentalDatagramApi::class)
class JvmSendErrorRealSocketTests {
    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun payload(size: Int = 64): ReadBuffer =
        BufferFactory.deterministic().allocate(size.bytes).also { buffer ->
            repeat(size) { buffer.writeByte(0x41) }
            buffer.resetForRead()
        }

    /**
     * A connected socket learns of the peer's ICMP port unreachable on its **next** send: the kernel
     * parks `ECONNREFUSED` on the socket and `send(2)` returns it (Linux consumes it in
     * `sock_alloc_send_pskb`, Darwin on the next `sosend`). Measured on this Mac: write #1 returns 64,
     * write #2 throws `PortUnreachableException`, and so on alternately. Deterministic on loopback —
     * the only way it does not happen is a host that filters ICMP on `lo`, which is a loud skip, not a
     * pass.
     */
    @Test
    fun icmpPortUnreachable_onConnectedLoopback_reportsPortUnreachable() =
        runBlocking(Dispatchers.IO) {
            // A port nothing listens on: the discard port, which no test binds (a port bound and closed here could be taken
            // before the send). The 4-tuple is what draws the ICMP.
            val sender = UdpSocket.connect(Dial("127.0.0.1", UNLISTENED_UDP_PORT))
            try {
                withTimeout(10_000) {
                    repeat(10) {
                        when (val answer = sender.send(payload())) {
                            DatagramSend.Dropped.Unreachable -> return@withTimeout
                            DatagramSend.Sent -> Unit
                            else -> fail("the JDK's PortUnreachableException must reach a consumer as a path that is gone, not as $answer")
                        }
                        delay(100)
                    }
                    recordSkip(
                        JvmSendErrorRealSocketTests::class,
                        SkipReason.HostBehaviourDiffers(
                            "ten sends to a closed loopback port on a connected socket all returned normally — this host " +
                                "does not deliver ICMP port unreachable on lo, so the send-side mapping cannot be reached here",
                        ),
                        gate = SkipGate.HostCannotProvideIt("ICMP port unreachable on loopback"),
                    )
                }
            } finally {
                sender.close()
            }
        }

    /**
     * The NIO channel closed underneath this library's own `closed` flag — the race `close()` and an
     * in-flight send can run — is dropped as Closed, the answer a send after `close()` gives, so the
     * two shutdown paths agree.
     */
    @Test
    fun nioChannelClosedUnderTheSend_isDroppedAsClosed() =
        runBlocking(Dispatchers.IO) {
            val nio = NioChannel.open()
            nio.configureBlocking(false)
            nio.bind(InetSocketAddress("127.0.0.1", 0))
            val local = InternedJvmSocketAddress(nio.localAddress as InetSocketAddress)
            val channel = AnyPeerNioDatagramChannel(channel = nio, localAddress = local)
            nio.close()
            assertEquals(DatagramSend.Dropped.Closed, channel.send(local, payload()))
            channel.close()
        }

    /**
     * A broadcast from a socket that was not allowed one is refused (EACCES): the answer is a failure that says so, and the socket stays open.
     * Not on Windows, which sends it: its half of the mapping is pinned by [JvmSendErrorMappingTests].
     */
    @Test
    fun aBroadcastTheSystemRefuses_isAnsweredAsAFailure() =
        runBlocking(Dispatchers.IO) {
            if (isWindows) {
                return@runBlocking recordSkip(
                    JvmSendErrorRealSocketTests::class,
                    SkipReason.HostBehaviourDiffers("Windows sends a broadcast from a socket that did not ask for the right"),
                    gate = SkipGate.HostCannotProvideIt("a refused broadcast"),
                )
            }
            // Linux has a broadcast address on the loopback too, which needs no route off the host: without one it answers "unreachable" to the general one.
            val broadcast = if (System.getProperty("os.name") == "Linux") "127.255.255.255" else "255.255.255.255"
            val channel = UdpSocket.bind(BindTo.at(IpAddress("0.0.0.0"), LocalPort.Ephemeral))
            try {
                assertIs<DatagramSendError.BroadcastRefused>(
                    failed { channel.send(SocketAddress(IpAddress(broadcast), Port(9)), payload()) },
                )
                assertTrue(channel.isOpen, "a refused send ends no socket")
            } finally {
                channel.close()
            }
        }

    /**
     * A socket bound to the **v6 loopback** has no route to a global v6 address, and no default route
     * can supply one: `::1` is not a source address any off-link path will accept. That makes the
     * unreachable case reproducible on a desk, which reserved and TEST-NET destinations are not —
     * measured today, this Mac quietly forwarded `240.0.0.1`, `192.0.2.1`, `2001:db8::1` (from `::`)
     * and unscoped `fe80::1` up its default route and threw nothing.
     *
     * Both native paths are driven, because they fail differently and only one of them has a type:
     * `send0` raises `NoRouteToHostException`, `write0` raises a bare `IOException("No route to host")`.
     * The connected one is the path that matters — a QUIC connection is a connected socket — and it is
     * the one a types-only mapping cannot classify.
     *
     * Later rungs are kept as fallbacks for a host whose v6 loopback is absent or whose kernel refuses
     * at `connect()`/`bind()` instead of at send time. A host that refuses none of them records a loud
     * skip; the mapping itself stays pinned by [JvmSendErrorMappingTests].
     */
    @Test
    fun unroutableDestination_reportsUnreachable_onBothNativePaths() =
        runBlocking(Dispatchers.IO) {
            withTimeout(30_000) {
                val rungs =
                    listOf<Pair<String, suspend () -> DatagramSend>>(
                        "send0: bound ::1, addressed send to 2001:db8::1" to {
                            val s =
                                v6LoopbackChannel { nio ->
                                    AnyPeerNioDatagramChannel(nio, InternedJvmSocketAddress(nio.localAddress as InetSocketAddress))
                                }
                            try {
                                s.send(resolved(Host("2001:db8::1"), Port(9)), payload())
                            } finally {
                                s.close()
                            }
                        },
                        "write0: bound ::1, connected write to 2001:db8::1" to {
                            val peer = resolved(Host("2001:db8::1"), Port(9))
                            val s =
                                v6LoopbackChannel { nio ->
                                    nio.connect(InetSocketAddress("2001:db8::1", 9))
                                    OnePeerNioDatagramChannel(
                                        nio,
                                        peer,
                                        LocalAddress.of(InternedJvmSocketAddress(nio.localAddress as InetSocketAddress)),
                                    )
                                }
                            try {
                                s.send(payload())
                            } finally {
                                s.close()
                            }
                        },
                        "connected write to 240.0.0.1" to {
                            val s = UdpSocket.connect(Dial("240.0.0.1", 9))
                            try {
                                s.send(payload())
                            } finally {
                                s.close()
                            }
                        },
                        "addressed send to 240.0.0.1" to {
                            val s = UdpSocket.bind(BindTo.at(IpAddress("0.0.0.0"), LocalPort.Ephemeral))
                            try {
                                s.send(resolved(Host("240.0.0.1"), Port(9)), payload())
                            } finally {
                                s.close()
                            }
                        },
                    )
                val outcomes = mutableListOf<String>()
                var reached = 0
                for ((name, rung) in rungs) {
                    try {
                        val answer = rung()
                        if (answer == DatagramSend.Sent) {
                            outcomes += "$name: accepted"
                            continue
                        }
                        val error = (answer as? DatagramSend.Failed)?.error
                        if (onAndroidRuntime && error is DatagramSendError.NotPermitted) {
                            // Android's per-network routing answers a destination with no route with EPERM (the `prohibit` rules
                            // netd installs), which is NotPermitted by the mapping's own rule, not Unreachable. Seen on a device.
                            outcomes += "$name: ART answered NotPermitted (EPERM) where a JDK host says no route"
                            continue
                        }
                        val cause = (error as? DatagramSendError.Transport)?.cause
                        if (isWindows && cause is BindException && cause.message == "Cannot assign requested address: sendto") {
                            // Windows answers a send from a socket bound to ::1 to a global v6 address with WSAEADDRNOTAVAIL (10049), not a
                            // route error (seen on a GitHub Windows runner, 2026-12-22). The mapping files EADDRNOTAVAIL on a send as Transport
                            // on every host (see the Darwin case above), so this is the send0 path's answer there, and it counts as reached.
                            outcomes += "$name: Windows answered WSAEADDRNOTAVAIL, Transport by the mapping's own rule"
                            if (++reached == 2) return@withTimeout
                            continue
                        }
                        assertEquals<DatagramSend>(
                            DatagramSend.Dropped.Unreachable,
                            answer,
                            "$name: the host refused the route (cause $cause)",
                        )
                        // Both v6-loopback rungs are driven so the two native paths are each proven; the
                        // 240.0.0.1 fallbacks only have to work if neither of them could run.
                        if (++reached == 2) return@withTimeout
                    } catch (e: UdpConnectException) {
                        // The refusal came from connect(), before any send. Not the send mapping, but still the
                        // library's verdict on an unroutable peer, so it must be the typed Unreachable.
                        val error = assertIs<UdpConnectError.Unreachable>(e.error, "$name: connect refused the route")
                        outcomes += "$name: connect refused $error before the send"
                        // Windows resolves the route of a connected UDP socket in connect() (WSAENETUNREACH 10051,
                        // WSAEHOSTUNREACH 10065), so write0 never meets an unroutable peer there: the connected
                        // path's refusal IS this one, and the send0 rung supplies the other path.
                        if (isWindows) {
                            assertTrue(error.errno == 10051 || error.errno == 10065, "$name: Windows errno was ${error.errno}")
                            if (++reached == 2) return@withTimeout
                        }
                    } catch (e: IOException) {
                        // connect()/bind() refused before any send happened — not this library's send path.
                        outcomes += "$name: ${e::class.simpleName}(${e.message}) before the send"
                    }
                }
                if (reached > 0) return@withTimeout
                recordSkip(
                    JvmSendErrorRealSocketTests::class,
                    SkipReason.HostBehaviourDiffers("no rung was refused at send time on this host: $outcomes"),
                    gate = SkipGate.HostCannotProvideIt("an unroutable destination"),
                )
            }
        }

    /**
     * A non-blocking v6 channel bound to `::1` — a source address with no route off the host — handed
     * to [wrap], which owns it from then on. A throw anywhere before [wrap] returns closes the raw
     * channel rather than leaking the descriptor into the rest of the suite.
     */
    private fun <T> v6LoopbackChannel(wrap: (NioChannel) -> T): T {
        val nio = NioChannel.open(StandardProtocolFamily.INET6)
        return try {
            nio.configureBlocking(false)
            nio.bind(InetSocketAddress("::1", 0))
            wrap(nio)
        } catch (t: Throwable) {
            nio.close()
            throw t
        }
    }
}

/** A UDP port with nothing bound, for good: the discard port, which no test binds and a test host runs no service on. */
private const val UNLISTENED_UDP_PORT = 9
