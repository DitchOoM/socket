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
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.Dscp
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The datagram trichotomy conformance contract (`DatagramChannelConformanceTests`) run
 * against **real** JVM/Android NIO sockets on loopback — RFC Phase 2's "re-run the Phase 1 conformance
 * suite against real sockets." The in-memory baseline is green; this proves the NIO actuals
 * ([AnyPeerNioDatagramChannel] / [OnePeerNioDatagramChannel]) satisfy the same contract.
 *
 * Every channel binds to `127.0.0.1` so its `localAddress` is a routable loopback endpoint usable as
 * a send target (a wildcard bind would report `0.0.0.0`, which is not addressable). The `addr()`
 * helper is split per addressing mode: an [AnyPeerDatagramChannel]'s local address is plainly
 * non-null, a [OnePeerDatagramChannel]'s is the typed maybe-known `LocalAddress`.
 */
@OptIn(ExperimentalDatagramApi::class)
class UdpConformanceTests {
    private val opened = mutableListOf<Datagrams>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private suspend fun bind(): AnyPeerDatagramChannel =
        UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory()).also {
            opened.add(it)
        }

    private fun AnyPeerDatagramChannel.addr(): SocketAddress = localAddress

    private fun OnePeerDatagramChannel.addr(): SocketAddress = localAddress.fold({ it }, { error("no local address") })

    // The factory a caller reaches for by default: every platform's send takes it.
    private fun payload(text: String): ReadBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer
    }

    private fun CopiedReceive.text(): String {
        val d = assertIs<CopiedReceive.Received>(this).datagram
        return d.payload.readByteArray(d.payload.remaining()).decodeToString()
    }

    // withTimeout so a contract violation surfaces as a fast failure instead of hanging CI on a
    // never-arriving datagram. A timed-out receive cancels select() WITHOUT closing the socket.
    private suspend fun Datagrams.recv(timeoutMs: Long = 5_000): CopiedReceive = withTimeout(timeoutMs) { receiveCopied() }

    // Outer timeout bounds every test so a hung receive fails the run instead of stalling CI.
    private fun udpTest(body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = 60.seconds) { withContext(Dispatchers.Default) { withTimeout(20_000) { body() } } }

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

    @Test
    fun connectedSendUsesFixedPeerBothDirections() =
        udpTest {
            val server = bind()
            // Connect a client to the server's address; the destination-free send targets the fixed peer.
            val client =
                UdpSocket
                    .connect(
                        Dial.loopback(server.addr().port),
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        bufferFactory = datagramMemory(),
                    ).also {
                        opened.add(it)
                    }
            client.send(payload("ping")) // connected: routes to the fixed peer (server)
            val atServer = assertIs<CopiedReceive.Received>(server.recv()).datagram
            assertEquals("ping", atServer.payload.readByteArray(atServer.payload.remaining()).decodeToString())
            assertEquals(client.addr(), atServer.peer)

            // Server replies to the client's observed source; the connected client receives it.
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

    // ---- control plane (capability-gated §7.2; JVM NIO row of the §7.1 matrix) ----

    @Test
    fun fullSendControlPlaneIsAppliedWithoutThrowingAndDelivers() =
        udpTest {
            val a = bind()
            val b = bind()
            // ECN + DSCP (IP_TOS) and DF (IP_DONTFRAGMENT) all set — the socket options are applied and
            // the datagram still delivers. (JVM can't read them back; delivery + no-throw is the check.)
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
}
