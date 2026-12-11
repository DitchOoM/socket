@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.ApplePosixUdp
import com.ditchoom.quic.quiche.NwTeardown
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.edge.FirstPin
import com.ditchoom.quic.quiche.core.edge.NwConnector
import com.ditchoom.quic.quiche.core.edge.connect
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import platform.posix.close
import platform.posix.sockaddr_in
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The connection a promotion leaves on Network.framework, against a local UDP peer: it is still read, nothing tagged for
 * it is sent from it, and closing the second connection cancels it.
 */
class AppleNwLeftConnectionTests {
    @Test
    fun theLeftConnectionIsReadSendsNothingAndIsCancelledWithTheSecond() =
        recordedBlocking<Unit> {
            val peer = ApplePosixUdp.openBoundLoopbackSocket()
            val owned = ArrayList<NativeBytes>()

            fun native(size: Int) =
                assertIs<Addressed.Native>(NativeBytes.of(BufferFactory.network().allocate(size.bytes))).bytes.also {
                    owned +=
                        it
                }
            try {
                ApplePosixUdp.setReceiveTimeout(peer, RECEIVE_WAIT_MILLIS)
                val socket = NwConnector().connect("127.0.0.1", ApplePosixUdp.boundPortOf(peer), FirstPin.Default)
                val first = socket.socket.connection
                val io = with(socket.socket) { NwIo(connection, life, this.peer, host, port, {}) }
                io.start()
                val send = SendBatch(native(4 * SIZE), BatchLimits(4, SIZE))
                sendOn(io, send, SocketTicket.FIRST)
                val leftPort = sourcesAt(peer).single()

                val second = SocketTicket.FIRST.next()
                assertIs<Beside.Arriving>(io.openBeside(ANY, second, SocketPin.Default))
                withTimeout(5.seconds) { while (io.settleBeside() !is Beside.Opened) delay(5) }
                io.promote()

                memScoped {
                    val to = alloc<sockaddr_in>()
                    ApplePosixUdp.writeLoopbackAddr(to, leftPort)
                    ApplePosixUdp.sendTo(peer, byteArrayOf(LEFT_MARK), 1, to)
                }
                val buffers = List(4) { ReceiveBuffer(it, native(SIZE)) }
                val batch = ReceiveBatch(FixedPool(4) { buffers[it] }, BatchLimits(4, SIZE))
                val read =
                    withTimeout(5.seconds) {
                        while (true) {
                            when (io.receiveSecond(batch)) {
                                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast -> break
                                is ReceiveBatchResult.Nothing, is ReceiveBatchResult.Failed -> delay(5)
                            }
                        }
                        batch
                            .bufferAt(0)
                            .bytes
                            .byteAt(0)
                            .toByte()
                            .also { batch.release() }
                    }
                assertEquals(LEFT_MARK, read, "what reached the left connection was read")

                sendOn(io, send, SocketTicket.FIRST)
                assertEquals(emptyList(), sourcesAt(peer), "a datagram tagged for the left connection was sent")

                io.closeSecond()
                withTimeout(5.seconds) { while (first.teardown() !is NwTeardown.Cancelled) delay(5) }
                assertTrue(io.receiveSecond(batch) is ReceiveBatchResult.Nothing, "a closed left connection was read")
                io.close()
            } finally {
                owned.forEach { it.free() }
                close(peer)
            }
        }

    private fun sendOn(
        io: DatagramBatchIo,
        batch: SendBatch,
        ticket: SocketTicket,
    ) {
        batch.commit(SIZE, 0L, SendTarget.ConnectedPeer, ticket)
        assertIs<SendBatchResult.AllTaken>(io.send(batch))
        batch.took(batch.pending)
    }

    /** The source ports of what reaches [receiver] before it is quiet for the receive wait. */
    private fun sourcesAt(receiver: Int): List<Int> {
        val into = ByteArray(SIZE * 2)
        val ports = ArrayList<Int>()
        memScoped {
            val from = alloc<sockaddr_in>()
            while (ApplePosixUdp.receiveFrom(receiver, into, from) > 0) ports += ApplePosixUdp.readPort(from)
        }
        return ports
    }

    private companion object {
        const val SIZE = 1200
        const val LEFT_MARK: Byte = 0x4C
        const val RECEIVE_WAIT_MILLIS = 300L
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}
