package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.quiche.core.testing.jdk
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The JDK discards what a [DatagramChannel] receive cannot fit, without a word; a receive slot one byte longer than the
 * largest datagram shows it, and [NioOneByOne] drops and counts such a datagram instead of handing up its first bytes.
 */
class NioOneByOneTruncationTests {
    private val datagrams = DatagramClass.Standard
    private val limits = BatchLimits(maxDatagrams = 4, maxDatagramSize = datagrams.bytes)
    private val receiveBuffers = List(limits.maxDatagrams) { ReceiveBuffer(it, nativeBytes(datagrams.receiveSlotBytes)) }
    private val send = SendBatch(nativeBytes(limits.maxDatagrams * limits.maxDatagramSize), limits)

    @Test
    fun aDatagramLargerThanTheLargestIsCountedAsTruncatedAndNeverHandedUp() {
        DatagramChannel.open().use { server ->
            // ::1, on lo everywhere: WSL2 routes 127.0.0.1 through a 1,500-byte device that loses these datagrams' fragments.
            server.bind(InetSocketAddress("::1", 0))
            server.configureBlocking(false)
            DatagramChannel.open().use { sender ->
                val io = NioOneByOne(server, listOf(SendView(send.storage, jdk(send.storage))), receiveBuffers.map { jdk(it.bytes) })
                val batch = ReceiveBatch(FixedPool(limits.maxDatagrams) { receiveBuffers[it] }, limits)
                val sizes = listOf(1200, 2000, datagrams.bytes, datagrams.bytes + 1, 700)
                sizes.forEachIndexed { i, size ->
                    sender.send(ByteBuffer.wrap(ByteArray(size) { i.toByte() }), server.localAddress)
                }
                val whole = ArrayList<Pair<Int, Int>>()
                var truncated = 0
                val deadline = System.nanoTime() + WAIT_NANOS
                while (whole.size + truncated < sizes.size) {
                    if (System.nanoTime() > deadline) fail("$whole whole and $truncated truncated of ${sizes.size}")
                    val result = io.receive(batch)
                    truncated += batch.takeTruncated()
                    when (result) {
                        is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog, is ReceiveBatchResult.GotLast ->
                            for (i in 0 until batch.count) whole.add(batch.lengthAt(i) to batch.bufferAt(i).bytes.byteAt(0))
                        is ReceiveBatchResult.Nothing -> Thread.onSpinWait()
                        is ReceiveBatchResult.Failed -> fail("the receive failed")
                    }
                    batch.release()
                }
                assertEquals(listOf(1200 to 0, datagrams.bytes to 2, 700 to 4), whole, "the whole datagrams, each with its own bytes")
                assertEquals(2, truncated, "datagrams larger than the largest")
            }
        }
    }

    private companion object {
        const val WAIT_NANOS = 5_000_000_000L
    }
}
