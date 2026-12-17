package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A kernel that refuses the batched send call itself (a seccomp filter denying `sendmmsg`, a Darwin without
 * `sendmsg_x` taking what it was given) while it takes a datagram sent alone: the socket sends the refused batch one
 * datagram per call in the same send, keeps every datagram in order and byte for byte, and makes no batched call again.
 * A refusal the lone datagram meets too is that datagram's, and leaves the socket batching.
 */
class BatchedCallRefusedTests {
    private val real by lazy { nativeShim(BatchedCallRefusedTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val opened = ArrayList<NativeIo>()
    private val batchedCalls = AtomicInteger()
    private val loneCalls = AtomicInteger()

    /** The send buffers the test filled: a lone call's datagrams are read back out of them, to name each as the kernel was given it. */
    private val filled = ArrayList<SendBatch>()

    /** The datagram numbers the kernel was given by lone calls, in the order of the calls and of the datagrams within each. */
    private val handedToKernel = ArrayList<Int>()

    @AfterTest
    fun freeAll() {
        opened.forEach { it.close() }
        owned.forEach { it.free() }
    }

    /** Refuses every batched call with [code]; lone calls reach the kernel, or are refused with [lone] when it is set. */
    private fun refusing(
        code: SocketRefusal,
        lone: SocketRefusal? = null,
    ): NetShim =
        object : NetShim by real {
            override fun udpSend(
                fd: Int,
                family: Int,
                mode: Int,
                base: Long,
                stride: Int,
                records: Long,
                count: Int,
                segments: Int,
            ): Long {
                if (mode == ONE_BY_ONE) {
                    loneCalls.incrementAndGet()
                    val storage = filled.map { it.storage }.single { base >= it.address && base < it.address + it.capacity }
                    for (i in 0 until count) handedToKernel.add(storage.byteAt((base - storage.address).toInt() + i * stride))
                    if (lone != null) return lone.code.toLong() shl CODE_SHIFT
                    return real.udpSend(fd, family, mode, base, stride, records, count, segments)
                }
                batchedCalls.incrementAndGet()
                return code.code.toLong() shl CODE_SHIFT
            }
        }

    @Test
    fun aRefusedBatchedCallSendsEveryDatagramAloneInOrderAndTheSocketStaysOnOnePerCall() {
        listOf(SocketRefusal.ENoSys, SocketRefusal.EPerm, SocketRefusal.EInval, SocketRefusal.Unmapped).forEach { code ->
            batchedCalls.set(0)
            handedToKernel.clear()
            val shim = refusing(code)
            val (client, server) = pair(shim, UdpBatching.Newest)
            val sizes = List(BATCH) { if (it % 5 == 4) 700 else 1200 }
            val first = sendBatch()
            sizes.forEachIndexed { i, size -> first.put(i, size) }
            assertEquals(SendBatchResult.AllTaken, client.send(first), "$code")
            assertEquals(1, batchedCalls.get(), "$code: one batched call was refused")
            assertEquals(code, assertIs<SendCalls.OneByOne>(client.sendCalls).refusal, "$code")
            val second = sendBatch()
            sizes.forEachIndexed { i, size -> second.put(BATCH + i, size) }
            assertEquals(SendBatchResult.AllTaken, client.send(second), "$code")
            assertEquals(1, batchedCalls.get(), "$code: no batched call after the refusal")
            val numbers = List(2 * BATCH) { it }
            // What our code did, apart from what the network then did: each datagram went to the kernel once, in its own order.
            assertEquals(numbers, handedToKernel.toList(), "$code: the order the datagrams were handed to the kernel")
            val got = receiveAll(server, 2 * BATCH)
            val arrived = got.map { it.second }
            val lost = numbers - arrived.toSet()
            val twice = arrived.groupBy { it }.filterValues { it.size > 1 }.keys
            val wrongLength = got.filter { (length, number) -> number in numbers && length != (sizes + sizes)[number] }.map { it.second }
            assertEquals(emptyList(), lost, "$code: datagrams that never arrived")
            assertEquals(emptySet(), twice, "$code: datagrams that arrived twice")
            assertEquals(emptyList(), wrongLength, "$code: datagrams that arrived with another length than they were sent with")
            val outOfPlace = arrived.withIndex().filter { (position, number) -> position != number }
            assertEquals(
                emptyList(),
                outOfPlace.map { "arrival ${it.index} was datagram ${it.value}" },
                "$code: every datagram arrived once, whole, in an order other than sent (arrival order: $arrived)",
            )
        }
    }

    @Test
    fun aRefusalTheLoneDatagramMeetsTooIsTheDatagramsAndTheSocketKeepsBatching() {
        val shim = refusing(SocketRefusal.EPerm, lone = SocketRefusal.EPerm)
        val (client, _) = pair(shim, UdpBatching.Newest)
        val batch = sendBatch()
        repeat(4) { batch.put(it, 1200) }
        val result = assertIs<SendBatchResult.Partial>(client.send(batch))
        assertEquals(0, result.taken)
        assertEquals(UdpError.PermissionDenied, result.why)
        assertIs<SendCalls.AsProbed>(client.sendCalls)
    }

    @Test
    fun aRefusalForRoomOrSizeIsNeverTriedAlone() {
        listOf(SocketRefusal.EAgain to UdpError.WouldBlock, SocketRefusal.ENoBufs to UdpError.NoBufferSpace).forEach { (code, why) ->
            loneCalls.set(0)
            val (client, _) = pair(refusing(code), UdpBatching.WithoutSegments)
            val batch = sendBatch()
            repeat(4) { batch.put(it, 1200) }
            val result = assertIs<SendBatchResult.Partial>(client.send(batch), "$code")
            assertEquals(why, result.why, "$code")
            assertEquals(0, loneCalls.get(), "$code: no lone call")
            assertIs<SendCalls.AsProbed>(client.sendCalls, "$code")
        }
    }

    private fun pair(
        shim: NetShim,
        ceiling: UdpBatching,
    ): Pair<NativeIo, NativeIo> {
        assumeNativeStack()
        val server = open(real, SocketPeer.Unconnected, ceiling)
        val client = open(shim, SocketPeer.Connected(server.local()), ceiling)
        return client to server
    }

    private fun open(
        shim: NetShim,
        peer: SocketPeer,
        ceiling: UdpBatching,
    ): NativeIo {
        val socket =
            assertIs<NativeOpened.Opened>(
                NativeSocket.open(
                    shim,
                    native(NativeSocket.SPEC_BYTES),
                    InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    peer,
                    1 shl 20,
                    1 shl 20,
                    ceiling,
                    BATCH,
                ),
            ).socket
        // A batching every kernel here can be asked for, so the refusing shim is reached on every host.
        val io =
            NativeIo(
                shim,
                socket,
                listOf(native(NativeIo.SEND_RECORD * BATCH)),
                native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE),
                first = BatchCapability.Multi(BATCH),
            )
        opened.add(io)
        return io
    }

    private fun sendBatch(): SendBatch = SendBatch(native(BATCH * DATAGRAM), BatchLimits(BATCH, DATAGRAM)).also { filled.add(it) }

    /** Datagram [index]: [length] bytes, each the value [index], so a torn, lost or reordered one shows. */
    private fun SendBatch.put(
        index: Int,
        length: Int,
    ) {
        val at = nextOffset()
        for (b in 0 until length step 8) storage.putLong(at + minOf(b, length - 8), index * 0x0101010101010101L)
        commit(length, 0L, SendTarget.ConnectedPeer)
    }

    /** (length, the value every byte holds) of each datagram, in arrival order. */
    private fun receiveAll(
        io: NativeIo,
        expected: Int,
    ): List<Pair<Int, Int>> {
        val buffers = List(BATCH) { ReceiveBuffer(it, native(DATAGRAM)) }
        val batch = ReceiveBatch(FixedPool(BATCH) { buffers[it] }, BatchLimits(BATCH, DATAGRAM))
        val got = ArrayList<Pair<Int, Int>>()
        val until = System.nanoTime() + 5_000_000_000L
        while (got.size < expected && System.nanoTime() < until) {
            when (io.receive(batch)) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast ->
                    for (i in 0 until batch.count) {
                        val bytes = batch.bufferAt(i).bytes
                        val length = batch.lengthAt(i)
                        val first = bytes.byteAt(0)
                        for (b in 0 until length) assertEquals(first, bytes.byteAt(b), "datagram ${got.size} is torn at $b")
                        got.add(length to first.toInt())
                    }
                is ReceiveBatchResult.Nothing -> Thread.sleep(1)
                is ReceiveBatchResult.Failed -> Unit
            }
            batch.release()
        }
        return got
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val BATCH = 16
        const val DATAGRAM = 1500
        const val ONE_BY_ONE = 0
        const val CODE_SHIFT = 32
    }
}
