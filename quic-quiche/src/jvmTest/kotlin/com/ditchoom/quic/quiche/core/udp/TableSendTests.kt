package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A server's sends through its [SocketTable], against the real kernel: each run leaves by the socket its ticket names,
 * and a ticket whose socket was retired leaves by the listener, to the same peer, with nothing lost.
 */
class TableSendTests {
    private val shim by lazy { nativeShim(TableSendTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val opened = ArrayList<NativeIo>()

    @AfterTest
    fun freeAll() {
        opened.forEach { it.close() }
        owned.forEach { it.free() }
    }

    @Test
    fun eachRunLeavesByItsTicketsSocketAndARetiredTicketByTheListener() {
        assumeNativeStack()
        val listener = socket()
        val sibling = socket()
        val peer = socket()
        val peerIo = io(peer, SendFrom.Pair)
        val table = SocketTable(SocketSlot.Held(SocketTicket.FIRST, listener.cell, SocketScope.Wildcard, 6), capacity = 2)
        var closes = 0
        val slots =
            SocketSlots(table) { fd ->
                closes++
                shim.close(fd)
            }
        val beside = assertIs<Publish.Placed>(slots.publish(sibling.cell.descriptor(), SocketScope.Local(sibling.local), 6)).held
        val listenerIo = io(listener, SendFrom.Table(table))
        val to = SendTarget.ServerReply(peer.local, ReplySource.Undecodable)

        val batch = sendBatch()
        batch.put(1, to, beside.ticket)
        batch.put(2, to, SocketTicket.FIRST)
        assertIs<SendBatchResult.AllTaken>(listenerIo.send(batch))
        batch.took(batch.pending)
        assertEquals(listOf(1 to sibling.local.port, 2 to listener.local.port), receive(peerIo, 2))

        slots.retire(beside.ticket)
        assertEquals(1, closes, "no sender was inside: closed at once")
        batch.put(3, to, beside.ticket)
        assertIs<SendBatchResult.AllTaken>(listenerIo.send(batch))
        batch.took(batch.pending)
        assertEquals(listOf(3 to listener.local.port), receive(peerIo, 1), "the retired ticket's datagram left by the listener")
    }

    private fun socket(): NativeSocket =
        assertIs<NativeOpened.Opened>(
            NativeSocket.open(
                shim,
                native(NativeSocket.SPEC_BYTES),
                InetSocketAddress("::1", 0).toPathKey(),
                SocketPeer.Unconnected,
                1 shl 20,
                1 shl 20,
                UdpBatching.Newest,
                SLOTS,
            ),
        ).socket

    private fun io(
        socket: NativeSocket,
        from: SendFrom,
    ): NativeIo =
        NativeIo(
            shim,
            socket,
            listOf(native(NativeIo.SEND_RECORD * SLOTS)),
            native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE),
            sendFrom = from,
        ).also { opened.add(it) }

    private fun sendBatch(): SendBatch = SendBatch(native(SLOTS * DATAGRAM), BatchLimits(SLOTS, DATAGRAM))

    /** A 100-byte datagram whose bytes are all [mark], to [to] by the socket [on] names. */
    private fun SendBatch.put(
        mark: Int,
        to: SendTarget,
        on: SocketTicket,
    ) {
        val at = nextOffset()
        for (b in 0 until LENGTH) storage.putByte(at + b, mark.toByte())
        commit(LENGTH, 0L, to, on)
    }

    /**
     * (mark, source port) of each of [expected] datagrams, by mark. The order they arrived in is not returned: UDP does not
     * promise it, and on Linux datagrams sent from two sockets by one thread can come back swapped on loopback.
     */
    private fun receive(
        io: NativeIo,
        expected: Int,
    ): List<Pair<Int, Int>> {
        val batch = ReceiveBatch(FixedPool(SLOTS) { ReceiveBuffer(it, native(DATAGRAM)) }, BatchLimits(SLOTS, DATAGRAM))
        val got = ArrayList<Pair<Int, Int>>()
        val until = System.nanoTime() + 5_000_000_000L
        while (got.size < expected && System.nanoTime() < until) {
            when (io.receive(batch)) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast ->
                    for (i in 0 until batch.count) got.add(batch.bufferAt(i).bytes.byteAt(0) to batch.fromAt(i).port)
                is ReceiveBatchResult.Nothing -> Thread.sleep(1)
                is ReceiveBatchResult.Failed -> Unit
            }
            batch.release()
        }
        return got.sortedBy { it.first }
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val SLOTS = 8
        const val DATAGRAM = 1500
        const val LENGTH = 100
    }
}
