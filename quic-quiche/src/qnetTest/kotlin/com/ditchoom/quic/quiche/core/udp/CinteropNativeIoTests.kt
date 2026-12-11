package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.CinteropNetShim
import com.ditchoom.quic.quiche.NetBinding
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.tuning.UdpBatching
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The native stack's io on Kotlin/Native through the QNet cinterop: the same sockets, batching and records the JVM
 * reaches through FFM or JNI, so the K/N core loop can stand on them.
 */
class CinteropNativeIoTests {
    @Test
    fun aBatchArrivesAsItsDatagramsThroughTheCinteropBinding() {
        assertEquals(NetBinding.Cinterop, CinteropNetShim.binding)
        val loopback = PathKey(4, 0, 0L, 0x7f000001L)
        val server = open(loopback, SocketPeer.Unconnected)
        val client = open(loopback, SocketPeer.Connected(server.second))
        val batch = SendBatch(native(BATCH * DATAGRAM), BatchLimits(BATCH, DATAGRAM))
        val sizes = listOf(1200, 1200, 700, 1200)
        sizes.forEach { batch.commit(it, 0L, SendTarget.ConnectedPeer) }
        assertEquals(SendBatchResult.AllTaken, client.first.send(batch))
        val buffers = List(BATCH) { ReceiveBuffer(it, native(DATAGRAM)) }
        val receive = ReceiveBatch(FixedPool(BATCH) { buffers[it] }, BatchLimits(BATCH, DATAGRAM))
        val lengths = ArrayList<Int>()
        repeat(5_000) {
            if (lengths.size < sizes.size &&
                server.first.receive(receive).let { it is ReceiveBatchResult.Got || it is ReceiveBatchResult.GotLast }
            ) {
                for (i in 0 until receive.count) lengths.add(receive.lengthAt(i))
            }
            receive.release()
        }
        assertEquals(sizes, lengths)
        client.first.close()
        server.first.close()
    }

    @Test
    fun aDatagramLargerThanItsSlotIsCountedAsTruncatedThroughTheCinteropBinding() {
        // ::1, on lo everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that refuses these with DF.
        val loopback = PathKey(6, 0, 0L, 1L)
        val server = open(loopback, SocketPeer.Unconnected)
        val client = open(loopback, SocketPeer.Connected(server.second))
        val batch = SendBatch(native(BATCH * WIDE), BatchLimits(BATCH, WIDE))
        val sizes = listOf(1200, 2000, DATAGRAM, DATAGRAM + 1, 700)
        sizes.forEach { batch.commit(it, 0L, SendTarget.ConnectedPeer) }
        assertEquals(SendBatchResult.AllTaken, client.first.send(batch))
        val buffers = List(BATCH) { ReceiveBuffer(it, native(DATAGRAM)) }
        val receive = ReceiveBatch(FixedPool(BATCH) { buffers[it] }, BatchLimits(BATCH, DATAGRAM))
        val lengths = ArrayList<Int>()
        var truncated = 0
        repeat(5_000) {
            if (lengths.size + truncated < sizes.size &&
                server.first.receive(receive).let { it is ReceiveBatchResult.Got || it is ReceiveBatchResult.GotLast }
            ) {
                for (i in 0 until receive.count) lengths.add(receive.lengthAt(i))
            }
            truncated += receive.takeTruncated()
            receive.release()
        }
        assertEquals(listOf(1200, DATAGRAM, 700), lengths, "the whole datagrams")
        assertEquals(2, truncated, "datagrams larger than a slot")
        client.first.close()
        server.first.close()
    }

    private fun open(
        bind: PathKey,
        peer: SocketPeer,
    ): Pair<NativeIo, PathKey> {
        val opened =
            NativeSocket.open(
                CinteropNetShim,
                native(NativeSocket.SPEC_BYTES),
                bind,
                peer,
                1 shl 20,
                1 shl 20,
                UdpBatching.Newest,
                BATCH,
            )
        val socket = assertIs<NativeOpened.Opened>(opened).socket
        val io =
            NativeIo(
                CinteropNetShim,
                socket,
                listOf(native(NativeIo.SEND_RECORD * BATCH)),
                native(
                    NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE,
                ),
            )
        return io to socket.local
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferFactory.network().allocate(size.bytes))).bytes

    private companion object {
        const val BATCH = 8
        const val DATAGRAM = 1500
        const val WIDE = 2048
    }
}
