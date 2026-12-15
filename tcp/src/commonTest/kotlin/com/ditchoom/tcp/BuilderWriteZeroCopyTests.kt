@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.BoundaryCopies
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The link's own memory: native memory of its own, not a pool's (so nothing is staged, and the link's staging pool takes every run from it) that counts what the transport asked it for and every
 * byte a transport reports having copied across the managed boundary.
 */
internal class RecordingMemory(
    private val inner: BufferFactory = BufferFactory.deterministic(),
) : BufferFactory by inner,
    BoundaryCopies {
    var allocations = 0
        private set
    var copiedBytes = 0L
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        allocations++
        return inner.allocate(size, byteOrder)
    }

    override fun copied(bytes: Int) {
        copiedBytes += bytes
    }
}

/**
 * `socket.write { }` on a real loopback connection, on every TCP engine (owned loop, io_uring, Network.framework, Node): the
 * write is built in the link's own memory and the engine sends those runs where they were built, so no byte crosses the
 * managed boundary (`copiedBytes == 0`) and every byte arrives in order.
 */
class BuilderWriteZeroCopyTests {
    private fun run(size: Int): RecordingMemory {
        val memory = RecordingMemory()
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = ServerSocket.allocate()
            val flow = server.bind(-1, "127.0.0.1", 0)
            val accepted = CompletableDeferred<ClientSocket>()
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch { flow.collect { accepted.complete(it) } }
            val client = ClientSocket.allocate(TransportConfig.Default.withConnectTimeout(5.seconds).withBufferFactory(memory))
            client.open(server.port(), "127.0.0.1")
            val peer = accepted.await()
            try {
                assertTrue(client.memory === memory, "the link answers the memory it was given")
                // A write that finds the peer's window full waits for the peer to read (as it should), so the peer reads while
                // the write runs: where the kernel's buffers are small (Windows loopback) a write first, read after, never ends.
                val written =
                    scope.async {
                        client
                            .write {
                                var left = size
                                while (left >= 4) {
                                    writeInt(size - left)
                                    left -= 4
                                }
                                repeat(left) { writeByte(0) }
                            }.getOrElse { error("not written: $it") }
                    }
                var read = 0
                while (read < size) {
                    val bytes = peer.readBuffer(10.seconds)
                    while (bytes.remaining() >= 4 && read + 4 <= size - size % 4) {
                        assertEquals(read, bytes.readInt(), "in order at $read")
                        read += 4
                    }
                    while (bytes.hasRemaining() && read >= size - size % 4) {
                        bytes.readByte()
                        read++
                    }
                    if (read < size && !bytes.hasRemaining()) continue
                }
                written.await()
                assertEquals(size, read)
                assertTrue(memory.allocations > 0, "the write was built from the link's own memory")
            } finally {
                client.close()
                peer.close()
                server.close()
                job.cancel()
            }
        }
        return memory
    }

    @Test
    fun aSmallBuilderWriteIsBuiltInTheLinksMemoryAndCopiesNothing() {
        val memory = run(64)
        assertEquals(0L, memory.copiedBytes)
    }

    @Test
    fun aBuilderWriteLargerThanAnyKernelBufferIsReadWhileItIsWrittenAndCopiesNothing() {
        val memory = run(16 * 1024 * 1024)
        assertEquals(0L, memory.copiedBytes)
    }

    @Test
    fun aMultiRunBuilderWriteIsBuiltInTheLinksMemoryAndCopiesNothing() {
        val memory = run(300 * 1024)
        assertEquals(0L, memory.copiedBytes)
    }
}
