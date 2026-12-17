package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What a receive says follows from how many datagrams the kernel gave it, whatever the kernel's timing: a read that
 * filled every slot cannot say the socket was empty; a shorter one did find it empty. The kernel's answer is scripted
 * here, so no queue timing is involved.
 */
class ShortReadSaysEmptyTests {
    private val real by lazy { nativeShim(ShortReadSaysEmptyTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val opened = ArrayList<NativeIo>()

    @AfterTest
    fun freeAll() {
        opened.forEach { it.close() }
        owned.forEach { it.free() }
    }

    /** Answers every receive with [got] datagrams, as a kernel that had that many queued would. */
    private fun giving(got: Int): NetShim =
        object : NetShim by real {
            override fun udpRecv(
                fd: Int,
                mode: Int,
                records: Long,
                count: Int,
                size: Int,
            ): Long = minOf(got, count).toLong()
        }

    @Test
    fun aReadThatFilledEverySlotDoesNotSayTheSocketWasEmptyAndAShorterOneDoes() {
        assumeNativeStack()
        val slots = 2
        for (got in 0..slots) {
            val io = open(giving(got), slots)
            val buffers = List(slots) { ReceiveBuffer(it, native(DATAGRAM)) }
            val batch = ReceiveBatch(FixedPool(slots) { buffers[it] }, BatchLimits(slots, DATAGRAM))
            val result = io.receive(batch)
            when (got) {
                0 -> assertIs<ReceiveBatchResult.Nothing>(result, "$got taken")
                slots -> assertIs<ReceiveBatchResult.Got>(result, "$got taken")
                else -> assertIs<ReceiveBatchResult.GotLast>(result, "$got taken")
            }
            assertEquals(got, batch.count, "$got taken")
            batch.release()
        }
    }

    private fun open(
        shim: NetShim,
        slots: Int,
    ): NativeIo {
        val socket =
            assertIs<NativeOpened.Opened>(
                NativeSocket.open(
                    shim,
                    native(NativeSocket.SPEC_BYTES),
                    InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    SocketPeer.Unconnected,
                    1 shl 20,
                    1 shl 20,
                    UdpBatching.Newest,
                    slots,
                ),
            ).socket
        val io =
            NativeIo(
                shim,
                socket,
                listOf(native(NativeIo.SEND_RECORD * slots)),
                native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE),
                first = BatchCapability.Multi(slots),
            )
        opened.add(io)
        return io
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val DATAGRAM = 1500
    }
}
