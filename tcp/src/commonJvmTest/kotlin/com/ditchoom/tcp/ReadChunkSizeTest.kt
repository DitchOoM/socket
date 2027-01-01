package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.consume
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What one read holds is [IoTuning.readBufferSize] (twice that at most, once reads fill it), never the socket's SO_RCVBUF: a connection
 * with a read outstanding pins that buffer, and on Android (direct buffers in the Java heap, SO_RCVBUF 2 MB on a Pixel)
 * 128 SO_RCVBUF-sized ones ran the heap out. SO_RCVBUF is set to 4 MiB here, so a read sized by it cannot pass.
 */
class ReadChunkSizeTest {
    @Test
    fun ownedLoopReadsHoldTheConfiguredChunk() = assertReadsHoldTheChunk({ SeatTcpClientConnection(it, NetworkBinding.DefaultRoute) })

    /** A chunk below the read pool's own 64 KiB minimum is honoured, not rounded back up to it. */
    @Test
    fun aSmallerChunkIsHonoured() = assertReadsHoldTheChunk({ SeatTcpClientConnection(it, NetworkBinding.DefaultRoute) }, SMALL_CHUNK)

    /**
     * Owned-loop connections given one pool read from that pool, and a connection waiting on a read holds no buffer:
     * sixteen connections each read once, one after another, and the pool allocates at most one buffer. With a pool per
     * connection each would allocate (and then keep) its own. The pool is the test's own, so its misses are this test's
     * connections' and nobody else's: the process-wide `BufferPool.io` the default factory is counts every transport in
     * the JVM, which made this count another test's reads.
     */
    @Test
    fun ownedLoopConnectionsShareTheirReadBuffers() {
        val server = ServerSocket(0, 50, loopbackV4())
        val peers = ConcurrentLinkedQueue<java.net.Socket>()
        thread(isDaemon = true, name = "shared-read-peer") {
            repeat(CONNECTIONS) {
                val peer = server.accept()
                peers.add(peer)
                peer.getOutputStream().apply {
                    write(ByteArray(100) { 1 })
                    flush()
                }
            }
        }
        runBlocking {
            val pool = BufferPool(ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
            val config = TransportConfig.Default.leaked().withBufferFactory(pool)
            val sockets = List(CONNECTIONS) { SeatTcpClientConnection(TcpConfig.client(config), NetworkBinding.DefaultRoute) }
            try {
                sockets.forEach { it.open(Dial("127.0.0.1", server.localPort)) }
                val before = pool.stats().poolMisses
                sockets.forEach { socket ->
                    socket.read(Deadline.Within(10.seconds)) { skip() }.orReturn { why -> error("unexpected $why") }
                }
                val allocated = pool.stats().poolMisses - before
                check(allocated <= 1) { "$CONNECTIONS connections reading in turn allocated $allocated read buffers" }
            } finally {
                sockets.forEach { it.close() }
                peers.forEach { it.close() }
                server.close()
            }
        }
    }

    private fun assertReadsHoldTheChunk(
        newSocket: (TcpConfig) -> TcpClientConnection,
        chunk: Int =
            TransportConfig.Default
                .leaked()
                .io.readBufferSize
                .toIntClamped(),
    ) {
        val recorder = SizeRecorder()
        val config =
            TcpConfig.client(
                TransportConfig.Default
                    .leaked()
                    .withBufferFactory(
                        recorder,
                    ).withIo(IoTuning.Default.withReadBufferSize(chunk.bytes)),
                options = TcpOptions.Default.withReceiveBuffer((4 shl 20).bytes),
            )
        val server = ServerSocket(0, 50, loopbackV4())
        thread(isDaemon = true, name = "read-chunk-peer") {
            server.accept().use { peer ->
                peer.getOutputStream().apply {
                    write(ByteArray(PAYLOAD) { 1 })
                    flush()
                }
                peer.getInputStream().read()
            }
        }
        runBlocking {
            val socket = newSocket(config)
            try {
                socket.open(Dial("127.0.0.1", server.localPort))
                var got = 0
                while (got < PAYLOAD) {
                    got += socket.read(Deadline.Within(10.seconds)) { consume() }.orReturn { why -> error("unexpected $why") }
                }
            } finally {
                socket.close()
                server.close()
            }
        }
        // The room starts at the chunk and grows to at most twice it when reads fill it (AdaptiveReadSize): never SO_RCVBUF's 4 MiB.
        val sizes = recorder.sizes.toSet()
        assertEquals(true, chunk in sizes, "the first read's buffer is the chunk: $sizes")
        assertEquals(true, sizes.all { it == chunk || it == chunk * 2 }, "every read's buffer, bytes: $sizes")
    }

    private class SizeRecorder(
        private val delegate: BufferFactory = BufferFactory.Default,
    ) : BufferFactory by delegate {
        val sizes = ConcurrentLinkedQueue<Int>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            sizes.add(size.toIntClamped())
            return delegate.allocate(size, byteOrder)
        }
    }

    private companion object {
        const val PAYLOAD = 256 * 1024
        const val CONNECTIONS = 16
        const val SMALL_CHUNK = 16 * 1024
    }
}
