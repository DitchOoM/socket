package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedReads
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.io.OrderedWrites
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Mock [ClientToServerSocket] for protocol-level testing without network I/O.
 *
 * Enqueue server responses via [enqueueRead] / [enqueueReadBytes] and
 * inspect client writes via [writtenBuffers].
 */
@OptIn(InternalSocketApi::class)
class MockClientToServerSocket(
    private val config: TransportConfig = TransportConfig.Default.leaked(),
) : ClientToServerSocket {
    private var open = false

    override val tls: Tls get() = Tls.None
    private val readQueue = Channel<Result<ReadBuffer>>(Channel.UNLIMITED)
    val writtenBuffers = mutableListOf<ReadBuffer>()
    var openCalled = false
        private set

    fun enqueueRead(buffer: ReadBuffer) {
        readQueue.trySend(Result.success(buffer))
    }

    fun enqueueReadBytes(vararg bytes: Byte) {
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        for (b in bytes) buffer.writeByte(b)
        buffer.resetForRead()
        enqueueRead(buffer)
    }

    fun enqueueReadError(exception: Exception) {
        readQueue.trySend(Result.failure(exception))
    }

    fun simulateDisconnect() {
        open = false
        readQueue.trySend(Result.failure(SocketClosedException.General("Mock disconnect")))
    }

    override suspend fun open(
        port: Int,
        hostname: String?,
    ) {
        open = true
        openCalled = true
    }

    override val isOpen: Boolean get() = open

    override val readPolicy: Deadline get() = config.readPolicy
    override val writePolicy: Deadline get() = config.writePolicy

    private val reads = ScopedReads(OwnedChunks(::readOwned))
    override val scopedReads: ScopedReads get() = reads
    override val scopedSends: ScopedSends = ScopedSends(OrderedWrites(::writeAvailable), reads)

    private suspend fun readOwned(deadline: Duration): Outcome<ReadBuffer> =
        translateRead {
            if (!open) throw SocketClosedException.General("Mock socket is closed")
            withTimeout(deadline) { readQueue.receive() }.getOrThrow()
        }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        if (!open) throw SocketClosedException.General("Mock socket is closed")
        val bytes = buffer.remaining()
        // Copy the buffer content so the original can be reused
        val copy = BufferFactory.Default.allocate(bytes.bytes)
        copy.write(buffer)
        copy.resetForRead()
        writtenBuffers.add(copy)
        return WriteResult.Wrote.of(bytes, 0)
    }

    override suspend fun close() {
        scopedReads.close()
        open = false
        readQueue.close()
    }

    override fun abort() {
        scopedReads.close()
        open = false
        readQueue.close()
    }

    override suspend fun localPort() = 12345

    override suspend fun remotePort() = 80

    fun verifyWriteCount(expected: Int) {
        assertEquals(expected, writtenBuffers.size, "Expected $expected writes, got ${writtenBuffers.size}")
    }

    fun verifyOpened() {
        assertTrue(openCalled, "Expected open() to have been called")
    }
}
