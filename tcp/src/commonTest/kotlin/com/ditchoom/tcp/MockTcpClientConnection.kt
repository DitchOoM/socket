package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Mock [TcpClientEngine] for protocol-level testing without network I/O.
 *
 * Enqueue server responses via [enqueueRead] / [enqueueReadBytes] and
 * inspect client writes via [writtenBuffers].
 */
@OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
class MockTcpClientConnection(
    private val config: TransportConfig = TransportConfig.Default.leaked(),
) : TcpClientEngine {
    private var open = false

    override val tls: Tls get() = Tls.None

    override val given: EngineGiven get() = EngineGiven.Bare

    /** A mock has no peer and keeps what is sent, so nothing it took is missing. */
    override fun arrivalAtClose(): ArrivalAtClose = ArrivalAtClose.All

    /** The connection an app holds over this mock, once it is open: its ends are the mock's own. */
    val connection: TcpConnection by lazy {
        asConnection(ConnectionEnds(ConnectionPort.Known(Port(12345)), ConnectionPort.Known(Port(80))), Tls.None)
    }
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
        readQueue.trySend(Result.failure(TransportException(ClosedFault.Closed)))
    }

    override suspend fun open(to: Dial) {
        open = true
        openCalled = true
    }

    override val isOpen: Boolean get() = open

    override val readPolicy: Deadline get() = config.readPolicy
    override val writePolicy: Deadline get() = config.writePolicy

    private val reads = TcpReads(OwnedChunks(::readOwned))
    override val scopedReads: ScopedReads get() = reads
    override val scopedSends: ChunkedSends =
        ScopedSends(OrderedWrites(VirtualClock(), ::take, { buffers, deadline -> buffers.forEach { take(it, deadline) } }), reads)

    private suspend fun readOwned(deadline: Duration): Outcome<ReadBuffer, TransferFailed> =
        translateRead {
            if (!open) throw TransportException(ClosedFault.Closed)
            withTimeout(deadline) { readQueue.receive() }.getOrThrow()
        }

    private suspend fun take(
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        if (!open || writeFinished) throw TransportException(ClosedFault.Closed)
        val bytes = buffer.remaining()
        // Copy the buffer content so the original can be reused
        val copy = BufferFactory.Default.allocate(bytes.bytes)
        copy.write(buffer)
        copy.resetForRead()
        writtenBuffers.add(copy)
    }

    /** Whether the code under test ended its direction ([closeWrite]); writes then fail. */
    var writeFinished = false
        private set

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
        if (!open) return Outcome.failed(End.WeClosed(EndCode.None))
        writeFinished = true
        return Outcome.ok(Unit)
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

    override suspend fun localPort(): ConnectionPort = ConnectionPort.Known(Port(12345))

    override suspend fun remotePort(): ConnectionPort = ConnectionPort.Known(Port(80))

    fun verifyWriteCount(expected: Int) {
        assertEquals(expected, writtenBuffers.size, "Expected $expected writes, got ${writtenBuffers.size}")
    }

    fun verifyOpened() {
        assertTrue(openCalled, "Expected open() to have been called")
    }
}
