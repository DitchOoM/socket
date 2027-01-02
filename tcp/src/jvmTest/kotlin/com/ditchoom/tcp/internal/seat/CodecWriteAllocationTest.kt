@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.flush
import com.ditchoom.io.queue
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * (The value is a Byte: a boxed Int above 127 would be the test's own 16 B a message.)
 * `queue` of a small value into a link that can take it allocates nothing on the calling thread, on a real loopback
 * connection on the owned loop: the value is encoded straight into the link's pending run, and the burst's flush is
 * scheduled on the dispatcher without allocating. Held to exactly zero for a burst of [OPS] and for twice that.
 */
class CodecWriteAllocationTest {
    private fun withLink(test: suspend (TcpConnection, SocketChannel) -> Unit) =
        runBlocking {
            ServerSocketChannel.open().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0))
                val channel = SocketChannel.open(server.localAddress)
                val config =
                    TransportConfig.Default
                        .withBufferFactory(
                            OwnFactory,
                        ).withIo(IoTuning.Default.withReadBufferSize(MESSAGE.bytes))
                val link = SeatAcceptedTcpConnection(channel, TcpConfig.client(config))
                try {
                    server.accept().use { peer -> test(link.asTestConnection(), peer) }
                } finally {
                    link.close()
                }
            }
        }

    private object OwnFactory : BufferFactory by BufferFactory.Default

    private object Fixed : Codec<Byte> {
        override val wireSize: WireSize = WireSize.exact(MESSAGE.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Byte,
            context: EncodeContext,
        ) {
            repeat(MESSAGE) { buffer.writeByte(value) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Byte = buffer.readByte().also { buffer.position(buffer.position() + MESSAGE - 1) }
    }

    @Test
    fun aSmallCodecWriteAllocatesNothingPerMessage() =
        withLink { link, peer ->
            val drain = ByteBuffer.allocateDirect(2 * OPS * MESSAGE)

            // The window is opened in here, so the continuation of this suspend call is not charged to it.
            suspend fun burst(
                windows: AllocationWindows.Tally,
                count: Int,
            ) {
                windows.window {
                    var i = 0
                    while (i < count) {
                        link.queue(1.toByte(), Fixed).fold({ }, { error("$it") })
                        i++
                    }
                }
            }

            // Every byte of the burst is read before the next one: a flush never waits for a reader that comes after it.
            suspend fun settle(count: Int) {
                link.flush().fold({ }, { error("$it") })
                peer.takeExactly(count * MESSAGE, drain)
            }
            repeat(WARM_UP) {
                burst(AllocationWindows.Tally(), OPS)
                settle(OPS)
            }
            val once = AllocationWindows.Tally()
            repeat(ROUNDS) {
                burst(once, OPS)
                settle(OPS)
            }
            val twice = AllocationWindows.Tally()
            repeat(ROUNDS) {
                burst(twice, 2 * OPS)
                settle(2 * OPS)
            }
            assertEquals(0L, once.smallest, "bytes of a burst of $OPS 64 B writes, the smallest of $ROUNDS")
            assertEquals(0L, twice.smallest, "bytes of a burst of ${2 * OPS} 64 B writes, the smallest of $ROUNDS")
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val OPS = 100
        const val WARM_UP = 300
        const val ROUNDS = 8
    }
}
