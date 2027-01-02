package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.Dscp
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.SourceAddress
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The datagram trichotomy conformance contract run against **real** Node.js `dgram` sockets on loopback
 * — RFC Phase 4's "re-run the Phase 1/2/3 conformance suite against the net-new Node actual." Mirrors
 * the native `UdpNativeConformanceTests`, restricted to the platform-neutral contract (no JVM-specific
 * [SocketAddress] subtype assertions), plus the Node capability row (§7.1: only `hopLimitSend`).
 *
 * Node has no `runBlocking`; each test returns the [GlobalScope.promise] so Mocha awaits the real event
 * loop (a virtual-time `runTest` would break `dgram`'s real timers/IO). Every channel binds `127.0.0.1`
 * so its [AnyPeerDatagramChannel.localAddress] is a routable loopback endpoint usable as a send target.
 */
@OptIn(ExperimentalDatagramApi::class, DelicateCoroutinesApi::class)
class UdpNodeConformanceTests {
    private val opened = mutableListOf<Datagrams>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private suspend fun bind(): AnyPeerDatagramChannel =
        UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)).also {
            opened.add(it)
        }

    // Per-mode addr(): the addressed refinement's localAddress is plainly non-null; the connected
    // refinement's is the typed maybe-known LocalAddress (known here — every test binds loopback).
    private fun AnyPeerDatagramChannel.addr(): SocketAddress = localAddress

    private fun OnePeerDatagramChannel.addr(): SocketAddress = localAddress.fold({ it }, { error("no local address") })

    private fun payload(text: String): PlatformBuffer {
        val bytes = text.encodeToByteArray()
        val buf = BufferFactory.deterministic().allocate(bytes.size.bytes)
        buf.writeBytes(bytes, 0, bytes.size)
        buf.resetForRead()
        return buf
    }

    private fun CopiedReceive.text(): String {
        val d = assertIs<CopiedReceive.Received>(this).datagram
        return d.payload.readByteArray(d.payload.remaining()).decodeToString()
    }

    private suspend fun Datagrams.recv(timeoutMs: Long = 5_000): CopiedReceive = withTimeout(timeoutMs) { receiveCopied() }

    // Each test returns the Promise so Mocha awaits the real Node event loop.
    private fun udpTest(body: suspend CoroutineScope.() -> Unit) = GlobalScope.promise { withTimeout(20_000) { body() } }

    // ---- shape: pre-framed, addressed, unreliable ----

    @Test
    fun receivePreservesDatagramBoundaries() =
        udpTest {
            val a = bind()
            val b = bind()
            b.send(a.addr(), payload("one"))
            b.send(a.addr(), payload("two"))
            // Two sends → two whole datagrams, never "onetwo" or a fragment. Order is not part of the
            // contract: UDP does not promise it, and WSL2 mirrored networking routes 127.0.0.1 through a
            // multi-queue Hyper-V NIC that was measured delivering "two" first under load.
            assertEquals(listOf("one", "two"), listOf(a.recv().text(), a.recv().text()).sorted())
        }

    @Test
    fun unconnectedReceiveCarriesPerPacketPeer() =
        udpTest {
            val a = bind()
            val b = bind()
            b.send(a.addr(), payload("hi"))
            val d = assertIs<CopiedReceive.Received>(a.recv()).datagram
            assertEquals(b.addr(), d.peer)
        }

    @Test
    fun unconnectedSendRoutesByDestination() =
        udpTest {
            val a = bind()
            val b = bind()
            val c = bind()
            a.send(b.addr(), payload("toB"))
            a.send(c.addr(), payload("toC"))
            assertEquals("toB", b.recv().text())
            assertEquals("toC", c.recv().text())
        }

    @Test
    fun datagramToUnboundDestinationIsDropped() =
        udpTest {
            val a = bind()
            // Nothing bound at this loopback port — unreliable drop, must not throw.
            a.send(resolved(Host("127.0.0.1"), Port(1)), payload("void"))
        }

    /** Port 0 is no address a caller could answer: such a datagram is passed over, and the ones after it are delivered. */
    @Test
    fun aDatagramFromPortZeroIsPassedOverAndTheNextOneIsDelivered() =
        udpTest {
            val socket = createDgramSocket(DgramKind.V4)
            val a = suspendCoroutine { opened -> socket.bind(0, "127.0.0.1") { opened.resume(AnyPeerNodeDatagramChannel(socket)) } }
            opened.add(a)
            val emitter = socket.asDynamic()
            emitter.emit("message", Uint8Array(1), js("({ address: '127.0.0.1', family: 'IPv4', port: 0 })"))
            bind().send(a.addr(), payload("next"))
            assertEquals("next", a.recv().text())
        }

    /** A socket Node says is not connected or shut down is gone for good: a parked receive ends, and says that the system took it. */
    @Test
    fun aSocketTheSystemTookBackEndsAParkedReceiveAndSaysSo() =
        udpTest {
            val socket = createDgramSocket(DgramKind.V4)
            val a = suspendCoroutine { opened -> socket.bind(0, "127.0.0.1") { opened.resume(AnyPeerNodeDatagramChannel(socket)) } }
            this@UdpNodeConformanceTests.opened.add(a)
            val parked = async { a.recv() }
            yield()
            socket.asDynamic().emit("error", js("({ code: 'ENOTCONN' })"))
            assertEquals(LossKind.DestroyedByOs, assertIs<End.Lost>(assertIs<CopiedReceive.Closed>(parked.await()).end).why)
            assertFalse(a.isOpen)
        }

    /** An ICMP answer to an earlier send is word of the path: the socket reads on, and a receive that was parked still hears the next datagram. */
    @Test
    fun anUnreachableAnswerLeavesTheSocketOpen() =
        udpTest {
            val socket = createDgramSocket(DgramKind.V4)
            val a = suspendCoroutine { opened -> socket.bind(0, "127.0.0.1") { opened.resume(AnyPeerNodeDatagramChannel(socket)) } }
            this@UdpNodeConformanceTests.opened.add(a)
            val parked = async { a.recv() }
            yield()
            socket.asDynamic().emit("error", js("({ code: 'ECONNREFUSED' })"))
            bind().send(a.addr(), payload("still here"))
            assertEquals("still here", parked.await().text())
            assertTrue(a.isOpen)
        }

    /** What the system says afterwards about one peer's datagram is not told to the next send, which goes to another peer. */
    @Test
    fun anUnreachablePeerDoesNotCostTheNextPeerItsDatagram() =
        udpTest {
            val a = UdpSocket.bind(BindTo.at(IpAddress("::1"), LocalPort.Ephemeral)).also { opened.add(it) }
            val b = UdpSocket.bind(BindTo.at(IpAddress("::1"), LocalPort.Ephemeral)).also { opened.add(it) }
            // A socket on the loopback address has no route to the documentation prefix: nothing leaves the host.
            assertEquals(DatagramSend.Sent, a.send(SocketAddress(IpAddress("2001:db8::1"), Port(9)), payload("lost")))
            b.send(a.addr(), payload("a turn of the event loop, in which Node says so"))
            a.recv()
            assertEquals(DatagramSend.Sent, a.send(b.addr(), payload("next")))
            assertEquals("next", b.recv().text())
        }

    @Test
    fun connectedSendUsesFixedPeerBothDirections() =
        udpTest {
            val server = bind()
            val client =
                UdpSocket
                    .connect(
                        Dial("127.0.0.1", server.addr().port),
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    ).also {
                        opened.add(it)
                    }
            client.send(payload("ping")) // connected: no destination parameter — targets the fixed peer (server)
            val atServer = assertIs<CopiedReceive.Received>(server.recv()).datagram
            assertEquals("ping", atServer.payload.readByteArray(atServer.payload.remaining()).decodeToString())
            assertEquals(client.addr(), atServer.peer)

            server.send(client.addr(), payload("pong"))
            val atClient = assertIs<CopiedReceive.Received>(client.recv()).datagram
            assertEquals(server.addr(), atClient.peer)
            assertEquals("pong", atClient.payload.readByteArray(atClient.payload.remaining()).decodeToString())
        }

    // ---- lifecycle ----

    @Test
    fun closeMakesReceiveReturnClosedAndIsOpenFalse() =
        udpTest {
            val a = bind()
            assertTrue(a.isOpen)
            a.close()
            assertFalse(a.isOpen)
            assertIs<CopiedReceive.Closed>(a.recv())
        }

    @Test
    fun sendAfterCloseIsDroppedAsClosed() =
        udpTest {
            val a = bind()
            val b = bind()
            a.close()
            assertEquals(DatagramSend.Dropped.Closed, a.send(b.addr(), payload("x")))
        }

    @Test
    fun sendDoesNotConsumeCallerBuffer() =
        udpTest {
            val a = bind()
            val b = bind()
            val buf = payload("keep")
            val before = buf.remaining()
            a.send(b.addr(), buf)
            assertEquals(before, buf.remaining(), "send must not consume the caller's payload buffer")
            assertEquals("keep", b.recv().text())
        }

    @Test
    fun maxWritableSizeIsPositive() =
        udpTest {
            assertTrue(bind().maxPayload > ByteCount.ZERO)
        }

    // ---- control plane (capability-gated §7.2; Node `dgram` row of §7.1) ----

    @Test
    fun capabilitiesMatchTheNodeDgramCeiling() =
        udpTest {
            val caps = bind().capabilities
            // Node `dgram` exposes only setTTL — hopLimitSend is the sole supported knob.
            assertTrue((caps[DatagramCapability.HopLimitSend] == Support.Present), "dgram.setTTL should be supported")
            // Everything else is absent (§7.1 Node column): no ECN/DSCP/DF send, no recv ancillary data.
            assertFalse((caps[DatagramCapability.EcnSend] == Support.Present))
            assertFalse((caps[DatagramCapability.EcnReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.DscpSend] == Support.Present))
            assertFalse((caps[DatagramCapability.DontFragment] == Support.Present))
            assertFalse((caps[DatagramCapability.HopLimitReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.LocalAddressReceive] == Support.Present))
            assertFalse((caps[DatagramCapability.SourceAddressSelect] == Support.Present))
            assertFalse((caps[DatagramCapability.Multicast] == Support.Present))
        }

    @Test
    fun controlPlaneDegradesToSentinelsWhenAbsent() =
        udpTest {
            val a = bind()
            val b = bind()
            b.send(
                a.addr(),
                payload("cp"),
                options =
                    DatagramSendOptions.Default
                        .withEcn(
                            EcnPreference.Ect0,
                        ).withHopLimit((HopLimitPreference.Hops.of(55) as HopLimitPreference.Hops.Made.Ok).hops)
                        .withSource(SourceAddress.From(b.addr())),
            )
            val caps = a.capabilities
            val d = assertIs<CopiedReceive.Received>(a.recv()).datagram
            if (!(caps[DatagramCapability.EcnReceive] == Support.Present)) assertEquals(Ecn.Unknown, d.ecn)
            if (!(caps[DatagramCapability.HopLimitReceive] == Support.Present)) assertEquals(HopLimit.Unknown, d.hopLimit)
            if (!(caps[DatagramCapability.LocalAddressReceive] == Support.Present)) assertFalse(d.localAddress.fold({ true }, { false }))
        }

    @Test
    fun fullSendControlPlaneIsAppliedWithoutThrowingAndDelivers() =
        udpTest {
            val a = bind()
            val b = bind()
            // hopLimit (setTTL) is applied; ECN/DSCP/DF are no-ops Node lacks. Delivery + no-throw is
            // the check (Node can't read any of it back).
            b.send(
                a.addr(),
                payload("opts"),
                options =
                    DatagramSendOptions.Default
                        .withEcn(
                            EcnPreference.Ect0,
                        ).withDscp((Dscp.Code.of(46) as Dscp.Code.Made.Ok).dscp)
                        .withFragmentation(Fragmentation.Forbidden)
                        .withHopLimit((HopLimitPreference.Hops.of(10) as HopLimitPreference.Hops.Made.Ok).hops),
            )
            assertEquals("opts", a.recv().text())
        }

    // ---- batching hooks (§10.5) ----

    // ---- zero-alloc many-dest send target (RFC §4) ----

    @Test
    fun sendTargetOfManyDistinctPeersIsAFieldReadNotReconstruction() =
        udpTest {
            val a = bind()
            val peers = (0 until 64).map { resolved(Host("127.0.0.1"), Port(20_000 + it)) }
            // Sending to each distinct (unbound) peer is a non-throwing drop; the owned numeric
            // host:port is read straight off each SocketAddress, no reconstruction per destination.
            peers.forEach { a.send(it, payload("x")) }
        }
}
