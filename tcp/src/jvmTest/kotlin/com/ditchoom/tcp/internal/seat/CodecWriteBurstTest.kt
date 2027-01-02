@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.EarlyRuns
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `queue` over a real loopback connection on the owned loop: one operating-system call a burst, order kept, backpressure held. */
class CodecWriteBurstTest {
    private fun withLink(
        config: TransportConfig = TransportConfig.Default.leaked(),
        test: suspend (TcpConnection, SocketChannel) -> Unit,
    ) = runBlocking {
        WriteCounting.enable()
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0))
            val channel = SocketChannel.open(server.localAddress)
            val link = SeatAcceptedTcpConnection(channel, TcpConfig.client(config))
            try {
                server.accept().use { peer -> test(link.asTestConnection(), peer) }
            } finally {
                link.close()
            }
        }
    }

    private class Message(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    private fun osCalls(): Long = WriteCounting.snapshots()["jvm-seat"]?.osCalls ?: 0L

    /** Reads exactly [count] messages of [size] bytes off [peer], checking each one's index in order. */
    private fun SocketChannel.expect(
        count: Int,
        size: Int,
    ) {
        val message = ByteBuffer.allocate(size)
        for (i in 0 until count) {
            message.clear()
            while (message.hasRemaining()) check(read(message) >= 0) { "closed at message $i" }
            assertEquals(i, message.getInt(0), "message $i out of order")
        }
    }

    @Test
    fun aBurstOfSmallWritesIsOneOsCall() =
        withLink { link, peer ->
            val codec = Message(64)
            repeat(3) { round ->
                val before = osCalls()
                repeat(100) { link.queue(it, codec).fold({ }, { error("$it") }) }
                link.flush().fold({ }, { error("$it") })
                assertEquals(1L, osCalls() - before, "round $round: 100 messages, one OS call")
                peer.expect(100, 64)
            }
        }

    @Test
    fun aBurstOfOneThousandSmallWritesIsOneOsCall() =
        // The default lets a turn's first run leave early (two calls, EarlyRuns.FirstRun); every run in one gather is EarlyRuns.Never.
        withLink(
            TransportConfig.Default.leaked().withSendBudget(
                SendBudget(highBytes = 256 * 1024, lowBytes = 64 * 1024, early = EarlyRuns.Never),
            ),
        ) { link, peer ->
            val codec = Message(64)
            val before = osCalls()
            repeat(1000) { link.queue(it, codec).fold({ }, { error("$it") }) }
            link.flush().fold({ }, { error("$it") })
            assertEquals(1L, osCalls() - before, "1000 messages (4 runs), one OS call")
            peer.expect(1000, 64)
        }

    @Test
    fun aCloseInTheTurnOfTheWritesLosesNoByte() =
        withLink { link, peer ->
            val codec = Message(64)
            repeat(1000) { link.queue(it, codec).fold({ }, { error("$it") }) }
            link.closeInBackground() // no flush: close returns at once, a background flush finishes what was written
            peer.expect(1000, 64)
            val end = ByteBuffer.allocate(1)
            assertEquals(-1, peer.read(end), "then the peer sees the close")
        }

    @Test
    fun aCloseAfterAWriteWithNothingElseOwedClosesAtOnce() =
        withLink { link, peer ->
            val codec = Message(64)
            link.queue(7, codec).fold({ }, { error("$it") })
            link.flush().fold({ }, { error("$it") })
            peer.expect(0, 64)
            link.closeInBackground()
            val seven = ByteBuffer.allocate(64)
            while (seven.hasRemaining()) check(peer.read(seven) >= 0)
            assertEquals(7, seven.getInt(0))
            assertEquals(-1, peer.read(ByteBuffer.allocate(1)))
        }

    @Test
    fun aWriterPastTheHighMarkWaitsUntilThePeerReadsAndNothingIsLostOrReordered() =
        withLink { link, peer ->
            val codec = Message(1024)
            val total = 20_000 // 20 MB: well past the loopback's socket buffers and the 256 KiB budget
            coroutineScope {
                val written = AtomicInteger(0)
                val writer =
                    launch(Dispatchers.Default) {
                        for (i in 0 until total) {
                            link.queue(i, codec).fold({ }, { error("$it") })
                            written.incrementAndGet()
                        }
                    }
                // The peer reads nothing until the writer is parked: parked is the writer's own count standing still while it has
                // not finished (a writer that buffered all 20 MB would have finished, or kept counting), seen for a quiet window.
                var last = -1
                var quiet = 0
                var polls = 0
                while (quiet < QUIET_POLLS && polls++ < MAX_POLLS && writer.isActive) {
                    Thread.sleep(POLL_MILLIS)
                    val now = written.get()
                    quiet = if (now == last && now > 0) quiet + 1 else 0
                    last = now
                }
                assertTrue(writer.isActive, "the writer is parked: the peer has read nothing")
                assertTrue(written.get() < total, "the writer stopped short of $total messages while nobody read: ${written.get()}")
                peer.expect(total, 1024)
                writer.join()
                assertTrue(link.flush().fold({ true }, { false }))
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val POLL_MILLIS = 10L
        const val QUIET_POLLS = 20
        const val MAX_POLLS = 500
    }
}
