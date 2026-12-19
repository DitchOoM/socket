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
import com.ditchoom.io.write
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * (The value is a Byte: a boxed Int above 127 would be the test's own 16 B a message.)
 * A codec write of a small value into a link that can take it allocates nothing on the calling thread, on a real loopback
 * connection on the owned loop: the value is encoded straight into the link's pending run, and the burst's flush is
 * scheduled on the dispatcher without allocating. Held to exactly zero for a burst of [OPS] and for twice that.
 */
class CodecWriteAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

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
                    server.accept().use { peer -> test(link, peer) }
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

    private fun SocketChannel.drainReady(into: ByteBuffer) {
        configureBlocking(false)
        do into.clear() while (read(into) > 0)
        configureBlocking(true)
    }

    @Test
    fun aSmallCodecWriteAllocatesNothingPerMessage() =
        withLink { link, peer ->
            val drain = ByteBuffer.allocateDirect(4 * OPS * MESSAGE)
            val id = Thread.currentThread().threadId()

            suspend fun round(count: Int): Long {
                val before = threads.getThreadAllocatedBytes(id)
                var i = 0
                while (i < count) {
                    link.write(1.toByte(), Fixed).fold({ }, { error("$it") })
                    i++
                }
                return threads.getThreadAllocatedBytes(id) - before
            }

            suspend fun settle() {
                link.flush().fold({ }, { error("$it") })
                peer.drainReady(drain)
            }
            repeat(WARM_UP) {
                round(OPS)
                settle()
            }
            val once = List(ROUNDS) { round(OPS).also { settle() } }
            val twice = List(ROUNDS) { round(2 * OPS).also { settle() } }
            assertEquals(0L, once.min(), "bytes of a burst of $OPS 64 B writes: $once")
            assertEquals(0L, twice.min(), "bytes of a burst of ${2 * OPS} 64 B writes: $twice")
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val OPS = 100
        const val WARM_UP = 300
        const val ROUNDS = 8
    }
}
