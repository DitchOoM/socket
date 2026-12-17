package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.assumeIpv4LoopbackKeepsOrder
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The native stack's io against the real kernel, at every batching it offers here: a batch arrives as its datagrams,
 * each with its own length and bytes; a batch refused part way reports exactly how many datagrams went and leaves
 * the rest unsent, which is what a send lane's [SendBatch.took] relies on.
 */
class NativeIoTests {
    private val shim by lazy { nativeShim(NativeIoTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val opened = ArrayList<NativeIo>()

    /** The most datagrams one receive of the last [receiveAll] returned. */
    private var widestRead = 0

    /** Datagrams the last [receiveAll] found larger than a slot. */
    private var truncatedSeen = 0

    @AfterTest
    fun freeAll() {
        opened.forEach { it.close() }
        owned.forEach { it.free() }
    }

    @Test
    fun aBatchArrivesAsItsDatagramsAtEveryBatchingOnIpv4() {
        assumeIpv4LoopbackKeepsOrder(NativeIoTests::class)
        UdpBatching.entries.forEach { roundTrip(it, V4_LOOPBACK) }
    }

    @Test
    fun aBatchArrivesAsItsDatagramsAtEveryBatchingOnIpv6() = UdpBatching.entries.forEach { roundTrip(it, V6_LOOPBACK) }

    @Test
    fun aBatchRefusedPartWaySaysExactlyHowManyWentAtEveryBatching() =
        UdpBatching.entries.forEach { ceiling ->
            val server = open(V4_LOOPBACK, SocketPeer.Unconnected, ceiling)
            val client = open(V4_LOOPBACK, SocketPeer.Connected(server.local), ceiling)
            val batch = sendBatch()
            repeat(6) { i ->
                // The fourth goes where an IPv4 socket cannot send: an IPv6 address.
                val to = if (i == 3) PathKey(6, 4433, 0L, 1L) else client.local
                batch.put(i, 1000, SendTarget.ServerReply(to, ReplySource.Undecodable))
            }
            val result = assertIs<SendBatchResult.Partial>(server.io.send(batch), "$ceiling")
            assertEquals(3, result.taken, "$ceiling: datagrams taken before the refusal")
            assertEquals(3, receiveAll(client.io, 3).size, "$ceiling: datagrams that arrived")
        }

    @Test
    fun everySocketOpensWithDfSetAndSaysSo() {
        assumeNativeStack()
        listOf(V4_LOOPBACK, V6_LOOPBACK).forEach { host ->
            val socket =
                assertIs<NativeOpened.Opened>(
                    NativeSocket.open(
                        shim,
                        native(NativeSocket.SPEC_BYTES),
                        InetSocketAddress(host, 0).toPathKey(),
                        SocketPeer.Unconnected,
                        1 shl 20,
                        1 shl 20,
                        UdpBatching.Newest,
                        BATCH,
                    ),
                ).socket
            assertIs<DontFragment.Set>(socket.dontFragment, host)
            socket.cell.close { fd -> shim.close(fd) }
        }
    }

    @Test
    fun theKernelsBatchingIsProbedOnceAndReported() {
        val io = open(V4_LOOPBACK, SocketPeer.Unconnected, UdpBatching.Newest).io
        val described =
            when (val capability = io.capability) {
                is BatchCapability.OneByOne -> "OneByOne"
                is BatchCapability.Multi -> "Multi(${capability.maxDatagrams})"
                is BatchCapability.Segmented ->
                    "Segmented(${capability.maxDatagrams}, gso ${(capability.send as? Gso.On)?.maxSegments}, gro ${capability.receive})"
            }
        println("[qnet] ${shim.binding} on ${System.getProperty("os.name")} ${System.getProperty("os.version")}: $described")
    }

    @Test
    fun theProbeChoosesTheNewestBatchingTheCeilingAllows() {
        val all = 1 or 2 or 4
        // Linux: every batched call is public.
        assertIs<BatchCapability.Segmented>(NativeSocket.capabilityOf(all, 64, UdpBatching.Newest, 64))
        assertIs<BatchCapability.Multi>(NativeSocket.capabilityOf(all, 64, UdpBatching.WithoutSegments, 64))
        // A socket that coalesces its receives says so; one with no segmented send still receives segmented.
        val coalescing = NativeSocket.capabilityOf(all, 64, UdpBatching.Newest, 64, Gro.On)
        assertEquals(Gro.On, assertIs<BatchCapability.Segmented>(coalescing).receive)
        val receiveOnly = assertIs<BatchCapability.Segmented>(NativeSocket.capabilityOf(1 or 4, 0, UdpBatching.Newest, 64, Gro.On))
        assertIs<Gso.Off>(receiveOnly.send)
        assertIs<BatchCapability.Multi>(NativeSocket.capabilityOf(1, 0, UdpBatching.Newest, 64))
        assertIs<BatchCapability.OneByOne>(NativeSocket.capabilityOf(0, 0, UdpBatching.Newest, 64))
        assertIs<BatchCapability.OneByOne>(NativeSocket.capabilityOf(all, 64, UdpBatching.OneDatagramPerCall, 64))
        // Darwin's batched calls are outside its public SDK: an app-store build opts out of them, and only them.
        val darwin = 1 or 8
        assertIs<BatchCapability.Multi>(NativeSocket.capabilityOf(darwin, 0, UdpBatching.Newest, 64))
        assertIs<BatchCapability.OneByOne>(NativeSocket.capabilityOf(darwin, 0, UdpBatching.PublicCallsOnly, 64))
        assertIs<BatchCapability.Segmented>(NativeSocket.capabilityOf(all, 64, UdpBatching.PublicCallsOnly, 64))
    }

    @Test
    fun aSegmentedSendReachesAGroSocketAsTheDatagramsSentWithTheReceivePathReportingGro() {
        assumeIpv4LoopbackKeepsOrder(NativeIoTests::class)
        segmentedSendThroughGro(V4_LOOPBACK)
    }

    @Test
    fun aSegmentedSendReachesAGroSocketAsTheDatagramsSentOnIpv6() = segmentedSendThroughGro(V6_LOOPBACK)

    private fun segmentedSendThroughGro(host: String) {
        val server = open(host, SocketPeer.Unconnected, UdpBatching.Newest, GRO_SLOTS, GroRequest.Requested)
        val client = open(host, SocketPeer.Connected(server.local), UdpBatching.Newest, GRO_SLOTS)
        if (!System.getProperty("os.name").startsWith("Linux")) {
            // Only Linux and Android coalesce: elsewhere the socket says so and receives one datagram per message.
            assertIs<GroSetup.Unavailable>(server.socket.gro)
            assertEquals(Receiving.PerDatagram, server.socket.receiving)
            return
        }
        // UDP_GRO is Linux 5.0: an older kernel (Android 9 and 10 images run 4.x) refuses it and the socket says so.
        val coalescing = server.socket.gro is GroSetup.Enabled
        if (coalescing) {
            assertEquals(Receiving.Coalesced, server.socket.receiving)
            assertEquals(Gro.On, assertIs<BatchCapability.Segmented>(server.io.capability).receive)
        } else {
            assertIs<GroSetup.Refused>(server.socket.gro)
            assertEquals(Receiving.PerDatagram, server.socket.receiving)
        }
        // Two segmented groups of sixteen 1,200-byte datagrams each ending in a short one, then a lone datagram.
        val sizes = List(2) { List(16) { 1200 } + 500 }.flatten() + 1200
        val batch = sendBatch(GRO_SLOTS)
        sizes.forEachIndexed { i, size -> batch.put(i, size, SendTarget.ConnectedPeer) }
        assertEquals(SendBatchResult.AllTaken, client.io.send(batch))
        val got = receiveAll(server.io, sizes.size, GRO_SLOTS)
        assertEquals(sizes, got.map { it.first }, "$host: the lengths, by datagram number")
        assertEquals(List(sizes.size) { it }, got.map { it.second }, "$host: each datagram's own bytes")
        assertEquals(client.local, got.first().third, "$host: the source is the client")
        if (coalescing) assert(widestRead > 1) { "$host: no read held more than one datagram: the kernel did not coalesce" }
    }

    @Test
    fun aDatagramLargerThanItsSlotIsCountedAsTruncatedAndNeverHandedUpAtEveryBatching() {
        UdpBatching.entries.forEach { oversized(it, GroRequest.Declined) }
        oversized(UdpBatching.Newest, GroRequest.Requested)
    }

    /**
     * Whole datagrams between ones a byte and far past the slot, and a segmented run of datagrams each longer than a slot
     * (one coalesced message on a GRO socket): only the whole ones are handed up, each with its own bytes. Over ::1, on lo
     * everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that refuses these with DF and loses their fragments.
     */
    private fun oversized(
        ceiling: UdpBatching,
        gro: GroRequest,
    ) {
        val server = open(V6_LOOPBACK, SocketPeer.Unconnected, ceiling, GRO_SLOTS, gro)
        val client = open(V6_LOOPBACK, SocketPeer.Connected(server.local), ceiling, GRO_SLOTS)
        val sizes = listOf(1200, 2000, DATAGRAM, DATAGRAM + 1, 700) + List(4) { 1600 } + 900
        val batch = SendBatch(native(GRO_SLOTS * WIDE), BatchLimits(GRO_SLOTS, WIDE))
        sizes.forEachIndexed { i, size -> batch.put(i, size, SendTarget.ConnectedPeer) }
        assertEquals(SendBatchResult.AllTaken, client.io.send(batch), "$ceiling $gro")
        val got = receiveAll(server.io, sizes.size, GRO_SLOTS)
        assertEquals(listOf(1200, DATAGRAM, 700, 900), got.map { it.first }, "$ceiling $gro: the whole datagrams' lengths")
        assertEquals(listOf(0, 2, 4, 9), got.map { it.second }, "$ceiling $gro: the whole datagrams' own bytes")
        assertEquals(6, truncatedSeen, "$ceiling $gro: datagrams larger than a slot")
    }

    private fun roundTrip(
        ceiling: UdpBatching,
        host: String,
    ) {
        val server = open(host, SocketPeer.Unconnected, ceiling)
        val client = open(host, SocketPeer.Connected(server.local), ceiling)
        val sizes = listOf(1200, 1200, 1200, 1200, 1200, 700, 1200, 1200, 1200)
        val batch = sendBatch()
        sizes.forEachIndexed { i, size -> batch.put(i, size, SendTarget.ConnectedPeer) }
        assertEquals(SendBatchResult.AllTaken, client.io.send(batch), "$ceiling $host")
        val got = receiveAll(server.io, sizes.size)
        assertEquals(sizes, got.map { it.first }, "$ceiling $host: the lengths, by datagram number")
        assertEquals(List(sizes.size) { it }, got.map { it.second }, "$ceiling $host: each datagram's own bytes")
        assertEquals(client.local, got.first().third, "$ceiling $host: the source is the client")
    }

    private class Opened(
        val io: NativeIo,
        val local: PathKey,
        val socket: NativeSocket,
    )

    private fun open(
        host: String,
        peer: SocketPeer,
        ceiling: UdpBatching,
        slots: Int = BATCH,
        gro: GroRequest = GroRequest.Declined,
    ): Opened {
        assumeNativeStack()
        val socket =
            assertIs<NativeOpened.Opened>(
                NativeSocket.open(
                    shim,
                    native(NativeSocket.SPEC_BYTES),
                    InetSocketAddress(host, 0).toPathKey(),
                    peer,
                    1 shl 20,
                    1 shl 20,
                    ceiling,
                    slots,
                    gro,
                ),
            ).socket
        val io = NativeIo(shim, socket, listOf(native(NativeIo.SEND_RECORD * slots)), native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE))
        opened.add(io)
        return Opened(io, socket.local, socket)
    }

    @Test
    fun aReadThatStopsShortSaysTheSocketWasEmptyAndAFullOneDoesNot() {
        UdpBatching.entries.forEach { shortRead(it, GroRequest.Declined, BATCH) }
        shortRead(UdpBatching.Newest, GroRequest.Requested, GRO_SLOTS)
    }

    private fun shortRead(
        ceiling: UdpBatching,
        gro: GroRequest,
        slots: Int,
    ) {
        run {
            val server = open(V4_LOOPBACK, SocketPeer.Unconnected, ceiling, slots, gro)
            val client = open(V4_LOOPBACK, SocketPeer.Connected(server.local), ceiling, slots, gro)
            val send = sendBatch(slots)
            repeat(3) { send.put(it, 100, SendTarget.ConnectedPeer) }
            assertEquals(SendBatchResult.AllTaken, client.io.send(send), "$ceiling")
            val buffers = List(2) { ReceiveBuffer(it, native(DATAGRAM)) }
            val batch = ReceiveBatch(FixedPool(2) { buffers[it] }, BatchLimits(2, DATAGRAM))
            // How many of the three the kernel has queued when a read runs is the kernel's timing, not the library's:
            // loopback hands a datagram over in the sender's softirq, which a busy host may defer. What a read says is
            // a law of its own count, whenever it runs: a read that filled both slots cannot say the socket was empty,
            // a shorter one found it empty. Every datagram sent is read once, whichever way the reads split.
            var read = 0
            while (read < 3) {
                val result = readOnce(server.io, batch)
                val taken = batch.count
                if (taken == 2) {
                    assertEquals(false, result is ReceiveBatchResult.GotLast, "$ceiling: a full read does not say empty")
                } else {
                    assertEquals(1, taken, "$ceiling: a short read")
                    assertEquals(
                        true,
                        result is ReceiveBatchResult.GotLast || result is ReceiveBatchResult.GotWithBacklog,
                        "$ceiling: $result",
                    )
                }
                batch.release()
                read += taken
            }
            assertEquals(3, read, "$ceiling: every datagram once")
            assertIs<ReceiveBatchResult.Nothing>(server.io.receive(batch), "$ceiling: drained")
            // A datagram that comes after a short read is found by the next read: no wake-up is lost to it.
            client.io.send(sendBatch(slots).also { it.put(7, 100, SendTarget.ConnectedPeer) })
            readOnce(server.io, batch)
            assertEquals(1, batch.count, "$ceiling: the late datagram")
            assertEquals(
                7,
                batch
                    .bufferAt(0)
                    .bytes
                    .byteAt(0)
                    .toInt(),
                "$ceiling: its own bytes",
            )
            batch.release()
        }
    }

    /** The first receive that is not [ReceiveBatchResult.Nothing], within five seconds. */
    private fun readOnce(
        io: NativeIo,
        batch: ReceiveBatch,
    ): ReceiveBatchResult {
        val until = System.nanoTime() + 5_000_000_000L
        while (true) {
            val result = io.receive(batch)
            if (result !is ReceiveBatchResult.Nothing || System.nanoTime() > until) return result
            Thread.sleep(1)
        }
    }

    private fun sendBatch(slots: Int = BATCH): SendBatch = SendBatch(native(slots * DATAGRAM), BatchLimits(slots, DATAGRAM))

    /** Writes datagram [index] as [length] bytes of the value [index], so a torn or misplaced one shows. */
    private fun SendBatch.put(
        index: Int,
        length: Int,
        target: SendTarget,
    ) {
        val at = nextOffset()
        for (b in 0 until length step 8) storage.putLong(at + minOf(b, length - 8), index * 0x0101010101010101L)
        commit(length, 0L, target)
    }

    /**
     * (length, the value every byte holds, source) of each datagram, by that value, which is its number when sent. The order
     * they arrived in is not returned: UDP does not promise it, and on Linux a sender that moves to another CPU between two
     * sends can be overtaken on loopback.
     */
    private fun receiveAll(
        io: NativeIo,
        expected: Int,
        slots: Int = BATCH,
    ): List<Triple<Int, Int, PathKey>> {
        widestRead = 0
        truncatedSeen = 0
        val buffers = List(slots) { ReceiveBuffer(it, native(DATAGRAM)) }
        val batch = ReceiveBatch(FixedPool(slots) { buffers[it] }, BatchLimits(slots, DATAGRAM))
        val got = ArrayList<Triple<Int, Int, PathKey>>()
        val until = System.nanoTime() + 5_000_000_000L
        while (got.size + truncatedSeen < expected && System.nanoTime() < until) {
            val result = io.receive(batch)
            truncatedSeen += batch.takeTruncated()
            when (result) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast -> {
                    widestRead = maxOf(widestRead, batch.count)
                    for (i in 0 until batch.count) {
                        val bytes = batch.bufferAt(i).bytes
                        val length = batch.lengthAt(i)
                        val first = bytes.byteAt(0)
                        for (b in 0 until length) assertEquals(first, bytes.byteAt(b), "datagram ${got.size} is torn at $b")
                        got.add(Triple(length, first, batch.fromAt(i)))
                    }
                }
                is ReceiveBatchResult.Nothing -> Thread.sleep(1)
                is ReceiveBatchResult.Failed -> Unit
            }
            batch.release()
        }
        return got.sortedBy { it.second }
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val BATCH = 16
        const val GRO_SLOTS = 64
        const val DATAGRAM = 1500

        /** A send slot wider than a receive slot, for datagrams no receive slot holds. */
        const val WIDE = 2048
        const val V4_LOOPBACK = "127.0.0.1"
        const val V6_LOOPBACK = "::1"
    }
}
