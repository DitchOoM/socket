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
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The datagram trichotomy conformance contract (`DatagramChannelConformanceTests`) run
 * against **real** JVM/Android NIO sockets on loopback — RFC Phase 2's "re-run the Phase 1 conformance
 * suite against real sockets." The in-memory baseline is green; this proves the NIO actuals
 * ([AddressedNioDatagramChannel] / [ConnectedNioDatagramChannel]) satisfy the same contract.
 *
 * Every channel binds to `127.0.0.1` so its `localAddress` is a routable loopback endpoint usable as
 * a send target (a wildcard bind would report `0.0.0.0`, which is not addressable). The `addr()`
 * helper is split per addressing mode: an [AddressedDatagramChannel]'s local address is plainly
 * non-null, a [ConnectedDatagramChannel]'s is the typed maybe-known `LocalAddress`.
 */
@OptIn(ExperimentalDatagramApi::class)
class UdpConformanceTests {
    private val opened = mutableListOf<DatagramChannel>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private suspend fun bind(): AddressedDatagramChannel =
        UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)).also {
            opened.add(it)
        }

    private fun AddressedDatagramChannel.addr(): SocketAddress = localAddress

    private fun ConnectedDatagramChannel.addr(): SocketAddress = localAddress.orNull()!!

    // The factory a caller reaches for by default: every platform's send takes it.
    private fun payload(text: String): ReadBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer
    }

    private fun DatagramReadResult.text(): String {
        val d = assertIs<DatagramReadResult.Received>(this).datagram
        return d.payload.readByteArray(d.payload.remaining()).decodeToString()
    }

    // withTimeout so a contract violation surfaces as a fast failure instead of hanging CI on a
    // never-arriving datagram. A timed-out receive cancels select() WITHOUT closing the socket.
    private suspend fun DatagramChannel.recv(timeoutMs: Long = 5_000): DatagramReadResult = withTimeout(timeoutMs) { receive() }

    // Outer timeout bounds every test so a hung receive fails the run instead of stalling CI.
    private fun udpTest(body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = 60.seconds) { withContext(Dispatchers.Default) { withTimeout(20_000) { body() } } }

    // ---- shape: pre-framed, addressed, unreliable ----

    @Test
    fun receivePreservesDatagramBoundaries() =
        udpTest {
            val a = bind()
            val b = bind()
            b.send(payload("one"), to = a.addr())
            b.send(payload("two"), to = a.addr())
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
            b.send(payload("hi"), to = a.addr())
            val d = assertIs<DatagramReadResult.Received>(a.recv()).datagram
            assertEquals(b.addr(), d.peer)
        }

    @Test
    fun unconnectedSendRoutesByDestination() =
        udpTest {
            val a = bind()
            val b = bind()
            val c = bind()
            a.send(payload("toB"), to = b.addr())
            a.send(payload("toC"), to = c.addr())
            assertEquals("toB", b.recv().text())
            assertEquals("toC", c.recv().text())
        }

    @Test
    fun datagramToUnboundDestinationIsDropped() =
        udpTest {
            val a = bind()
            // Nothing bound at this loopback port — unreliable drop, must not throw.
            a.send(payload("void"), to = UdpSocket.resolve(Host("127.0.0.1"), Port(1)))
        }

    @Test
    fun connectedSendUsesFixedPeerBothDirections() =
        udpTest {
            val server = bind()
            // Connect a client to the server's address; the destination-free send targets the fixed peer.
            val client =
                UdpSocket.connect(Dial.loopback(server.addr().port), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)).also {
                    opened.add(it)
                }
            client.send(payload("ping")) // connected: routes to the fixed peer (server)
            val atServer = assertIs<DatagramReadResult.Received>(server.recv()).datagram
            assertEquals("ping", atServer.payload.readByteArray(atServer.payload.remaining()).decodeToString())
            assertEquals(client.addr(), atServer.peer)

            // Server replies to the client's observed source; the connected client receives it.
            server.send(payload("pong"), to = client.addr())
            val atClient = assertIs<DatagramReadResult.Received>(client.recv()).datagram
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
            assertIs<DatagramReadResult.Closed>(a.recv())
        }

    @Test
    fun sendAfterCloseThrows() =
        udpTest {
            val a = bind()
            val b = bind()
            a.close()
            assertFailsWith<IllegalStateException> { a.send(payload("x"), to = b.addr()) }
        }

    @Test
    fun sendDoesNotConsumeCallerBuffer() =
        udpTest {
            val a = bind()
            val b = bind()
            val buf = payload("keep")
            val before = buf.remaining()
            a.send(buf, to = b.addr())
            assertEquals(before, buf.remaining(), "send must not consume the caller's payload buffer")
            assertEquals("keep", b.recv().text())
        }

    @Test
    fun maxWritableSizeIsPositive() =
        udpTest {
            assertTrue(bind().maxWritableSize > ByteCount.ZERO)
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
                payload("opts"),
                to = a.addr(),
                options = DatagramSendOptions(ecn = EcnPreference.Ect0, dscp = 46, dontFragment = true, hopLimit = 10),
            )
            assertEquals("opts", a.recv().text())
        }

    // ---- batching hooks (§10.5) ----

    @Test
    fun sendBatchDefaultFansOut() =
        udpTest {
            val a = bind()
            val b = bind()
            a.sendBatch(
                listOf(
                    OutboundDatagram(payload("1"), to = b.addr()),
                    OutboundDatagram(payload("2"), to = b.addr()),
                    OutboundDatagram(payload("3"), to = b.addr()),
                ),
            )
            // Every datagram of the batch arrives whole; arrival order is not part of the UDP contract.
            assertEquals(listOf("1", "2", "3"), List(3) { b.recv().text() }.sorted())
        }

    @Test
    fun receiveBatchDefaultLoops() =
        udpTest {
            val a = bind()
            val b = bind()
            repeat(3) { b.send(payload("m$it"), to = a.addr()) }
            val batch = a.receiveBatch(3)
            assertEquals(3, batch.size)
            // receiveBatch hands back what arrived, in arrival order; UDP does not promise send order.
            assertEquals(listOf("m0", "m1", "m2"), batch.map { it.text() }.sorted())
        }

    @Test
    fun receiveBatchStopsAtClose() =
        udpTest {
            // On a real socket close() discards the kernel buffer, so the batch terminates at the first
            // Closed (a datagram queued before close is gone). The contract point — Closed ends the
            // batch early — still holds.
            val a = bind()
            a.close()
            val batch = a.receiveBatch(5)
            assertTrue(batch.isNotEmpty())
            assertIs<DatagramReadResult.Closed>(batch.last())
            assertTrue(batch.size <= 1)
        }
}
