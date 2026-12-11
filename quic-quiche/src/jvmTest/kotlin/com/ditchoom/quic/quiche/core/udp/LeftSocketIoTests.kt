package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.jdk
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The socket a promotion leaves, on the real kernel and both stacks: it is still read, nothing tagged for it is sent
 * from it, and closing the second socket closes it.
 */
class LeftSocketIoTests {
    private val shim by lazy { nativeShim(LeftSocketIoTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val channels = ArrayList<DatagramChannel>()
    private val buffers by lazy { List(BATCH) { ReceiveBuffer(it, native(DATAGRAM)) } }

    @AfterTest
    fun freeAll() {
        channels.forEach { it.close() }
        owned.forEach { it.free() }
    }

    @Test
    fun aJdkLeftChannelIsReadSendsNothingAndClosesWithTheSecond() {
        val server = server()
        val channel =
            DatagramChannel.open().apply {
                bind(InetSocketAddress("127.0.0.1", 0))
                connect(server.localAddress)
                configureBlocking(false)
            }
        val send = sendBatch()
        val io = NioOneByOne(channel, listOf(SendView(send.storage, jdk(send.storage))), buffers.map { jdk(it.bytes) })
        assertLeftIsReadOnly(server, io, (channel.localAddress as InetSocketAddress).port, send)
        io.close()
    }

    @Test
    fun aNativeLeftDescriptorIsReadSendsNothingAndClosesWithTheSecond() {
        assumeNativeStack()
        val server = server()
        val socket =
            assertIs<NativeOpened.Opened>(
                NativeSocket.open(
                    shim,
                    native(NativeSocket.SPEC_BYTES),
                    InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    SocketPeer.Connected((server.localAddress as InetSocketAddress).toPathKey()),
                    1 shl 20,
                    1 shl 20,
                    UdpBatching.WithoutSegments,
                    1,
                ),
            ).socket
        val io = NativeIo(shim, socket, listOf(native(NativeIo.SEND_RECORD * BATCH)), native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE))
        assertLeftIsReadOnly(server, io, io.local().port, sendBatch())
        io.close()
    }

    /** [io], carrying on [leftPort], promotes a second socket; the one it left is read, never written, then closed. */
    private fun assertLeftIsReadOnly(
        server: DatagramChannel,
        io: DatagramBatchIo,
        leftPort: Int,
        send: SendBatch,
    ) {
        val carrying = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SECOND, SocketPin.Default)).local.port
        io.promote()

        server.send(ByteBuffer.wrap(byteArrayOf(LEFT_MARK)), InetSocketAddress("127.0.0.1", leftPort))
        assertEquals(listOf(LEFT_MARK), readSecond(io), "what reached the left socket was read")

        // One datagram tagged for the left socket, one for the carrying one: only the carrying one leaves, from its own port.
        send.storage.putInt(0, LEFT_MARK.toInt())
        send.commit(4, 0L, SendTarget.ConnectedPeer, SocketTicket.FIRST)
        send.storage.putInt(send.nextOffset(), CARRYING_MARK.toInt())
        send.commit(4, 0L, SendTarget.ConnectedPeer, SECOND)
        io.send(send)
        send.took(send.pending)
        val arrived = receivedBy(server, expected = 1)
        assertEquals(listOf(carrying to CARRYING_MARK), arrived, "only the carrying socket sent, from $carrying; the left is $leftPort")

        io.closeSecond()
        // The port says the left socket was closed; its descriptor number may already be another socket's.
        DatagramChannel.open().use { probe -> probe.bind(InetSocketAddress("127.0.0.1", leftPort)) }
        assertTrue(readSecond(io, within = 50_000_000L).isEmpty(), "a closed left socket reads nothing")
    }

    /** What [io]'s second socket reads within [within] nanoseconds: the first byte of each datagram. */
    private fun readSecond(
        io: DatagramBatchIo,
        within: Long = 5_000_000_000L,
    ): List<Byte> {
        val batch = ReceiveBatch(FixedPool(BATCH) { buffers[it] }, BatchLimits(BATCH, DATAGRAM))
        val until = System.nanoTime() + within
        while (System.nanoTime() < until) {
            when (io.receiveSecond(batch)) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast -> {
                    val got =
                        (0 until batch.count).map {
                            batch
                                .bufferAt(it)
                                .bytes
                                .byteAt(0)
                                .toByte()
                        }
                    batch.release()
                    return got
                }
                is ReceiveBatchResult.Nothing, is ReceiveBatchResult.Failed -> Thread.sleep(1)
            }
            batch.release()
        }
        return emptyList()
    }

    /** The source port and first byte of what [server] receives: [expected] datagrams, and any more within 50 ms. */
    private fun receivedBy(
        server: DatagramChannel,
        expected: Int,
    ): List<Pair<Int, Byte>> {
        val got = ArrayList<Pair<Int, Byte>>()
        val into = ByteBuffer.allocate(DATAGRAM)
        var until = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < until) {
            into.clear()
            val from = server.receive(into) as? InetSocketAddress
            if (from == null) {
                Thread.sleep(1)
                continue
            }
            got += from.port to into.get(0)
            if (got.size == expected) until = minOf(until, System.nanoTime() + 50_000_000L)
        }
        return got
    }

    private fun server(): DatagramChannel =
        DatagramChannel.open().apply {
            bind(InetSocketAddress("127.0.0.1", 0))
            configureBlocking(false)
            channels.add(this)
        }

    private fun sendBatch(): SendBatch = SendBatch(native(BATCH * DATAGRAM), BatchLimits(BATCH, DATAGRAM))

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferFactory.network().allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val BATCH = 4
        const val DATAGRAM = 64
        const val LEFT_MARK: Byte = 0x4C
        const val CARRYING_MARK: Byte = 0x43
        val SECOND = SocketTicket(1)
        val LOOPBACK_ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000001L)
    }
}
