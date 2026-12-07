package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.socket.nio.NioClientSocket
import com.ditchoom.socket.nio.seat.SeatClientToServerSocket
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

    private fun assertReadsHoldTheChunk(newSocket: (TransportConfig) -> ClientToServerSocket) {
        val recorder = SizeRecorder()
        val config = TransportConfig(bufferFactory = recorder, io = IoTuning(receiveBuffer = 4 shl 20))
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
        assertEquals(setOf(TransportConfig().io.readBufferSize), recorder.sizes.toSet(), "every read's buffer, bytes")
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
    }
}
