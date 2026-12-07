package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.socket.nio.NioClientSocket
import com.ditchoom.socket.nio.seat.SeatClientToServerSocket
import com.ditchoom.socket.nio.seat.sharedSeatReads
import com.ditchoom.socket.nio2.AsyncClientSocket
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What one read holds on every JVM transport is [IoTuning.readBufferSize], never the socket's SO_RCVBUF: a connection
 * with a read outstanding pins that buffer, and on Android (direct buffers in the Java heap, SO_RCVBUF 2 MB on a Pixel)
 * 128 SO_RCVBUF-sized ones ran the heap out. SO_RCVBUF is set to 4 MiB here, so a read sized by it cannot pass.
 */
class ReadChunkSizeTest {
    @Test
    fun nio2ReadsHoldTheConfiguredChunk() = assertReadsHoldTheChunk(::AsyncClientSocket)

    @Test
    fun ownedLoopReadsHoldTheConfiguredChunk() = assertReadsHoldTheChunk(::SeatClientToServerSocket)

    @Test
    fun blockingNioReadsHoldTheConfiguredChunk() = assertReadsHoldTheChunk(::NioClientSocket)

    /** A chunk below the read pool's own 64 KiB minimum is honoured, not rounded back up to it. */
    @Test
    fun aSmallerChunkIsHonouredOnEveryTransport() {
        for (newSocket in listOf(::AsyncClientSocket, ::SeatClientToServerSocket, ::NioClientSocket)) {
            assertReadsHoldTheChunk(newSocket, SMALL_CHUNK)
        }
    }

    /**
     * Owned-loop connections on the default factory read from one shared pool, and a connection waiting on a read holds
     * no buffer: sixteen connections each read once, one after another, and the pool allocates at most one buffer.
     * With a pool per connection each would allocate (and then keep) its own.
     */
    @Test
    fun ownedLoopConnectionsShareTheirReadBuffers() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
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
            val sockets = List(CONNECTIONS) { SeatClientToServerSocket(TransportConfig()) }
            try {
                sockets.forEach { it.open(server.localPort, "127.0.0.1") }
                val before = sharedSeatReads.allocated
                sockets.forEach { socket ->
                    val read = socket.read(10.seconds)
                    check(read is ReadResult.Data) { "unexpected $read" }
                    (read.buffer as PlatformBuffer).freeNativeMemory()
                }
                val allocated = sharedSeatReads.allocated - before + sockets.sumOf { it.ownReadBuffersAllocated }
                check(allocated <= 1) { "$CONNECTIONS connections reading in turn allocated $allocated read buffers" }
            } finally {
                sockets.forEach { it.close() }
                peers.forEach { it.close() }
                server.close()
            }
        }
    }

    private fun assertReadsHoldTheChunk(
        newSocket: (TransportConfig) -> ClientToServerSocket,
        chunk: Int = TransportConfig().io.readBufferSize,
    ) {
        val recorder = SizeRecorder()
        val config = TransportConfig(bufferFactory = recorder, io = IoTuning(receiveBuffer = 4 shl 20, readBufferSize = chunk))
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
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
                socket.open(server.localPort, "127.0.0.1")
                var got = 0
                while (got < PAYLOAD) {
                    val read = socket.read(10.seconds)
                    check(read is ReadResult.Data) { "unexpected $read" }
                    got += read.buffer.remaining()
                    (read.buffer as PlatformBuffer).freeNativeMemory()
                }
            } finally {
                socket.close()
                server.close()
            }
        }
        assertEquals(setOf(chunk), recorder.sizes.toSet(), "every read's buffer, bytes")
    }

    private class SizeRecorder(
        private val delegate: BufferFactory = BufferFactory.Default,
    ) : BufferFactory by delegate {
        val sizes = ConcurrentLinkedQueue<Int>()

        override fun allocate(
            size: Int,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            sizes.add(size)
            return delegate.allocate(size, byteOrder)
        }
    }

    private companion object {
        const val PAYLOAD = 256 * 1024
        const val CONNECTIONS = 16
        const val SMALL_CHUNK = 16 * 1024
    }
}
