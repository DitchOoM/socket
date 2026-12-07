package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.data.freeIfData
import com.ditchoom.socket.ReadBufferSource
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.nio.ByteBufferClientSocket
import com.ditchoom.socket.nio.util.remoteAddressOrNull
import com.ditchoom.socket.offTheAndroidMainThread
import com.ditchoom.socket.translateRead
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import kotlin.time.Duration

/**
 * A TCP connection on the shared owned loops ([TcpSeat]): non-blocking NIO, written and read on the caller's thread
 * while the channel can take it, waiting on a loop when it cannot. The JVM's `allocate()` hands one out when
 * [jvmTcpTransport] is [JvmTcpTransport.OwnedLoop].
 */
internal abstract class SeatClientSocket(
    config: TransportConfig,
) : ByteBufferClientSocket<SocketChannel>(config) {
    /** The seat, made once the channel exists: by the connect that won, or at accept. */
    protected lateinit var seat: TcpSeat

    private val readMutex = Mutex()

    /**
     * Where this seat's reads take a buffer. The seat takes one only when the channel has bytes (an inline read, or the
     * loop's readable turn), and a read that finds none gives it straight back, so a waiting connection holds none. With
     * the default factory every seat shares [sharedSeatReads], which keeps at most 64 buffers for the whole process: read
     * memory follows the connections reading, not the connections open. (NIO2 cannot: its read owns a buffer while it
     * waits.)
     *
     * Under TLS no read buffer leaves the library (TLS copies the ciphertext out and the seat keeps what it did not take),
     * so a TLS seat takes raw buffers, with no pool handle: a take and its give-back allocate nothing. A plain seat's
     * buffers go to the caller, who frees them with `freeNativeMemory()`, so they keep their handle.
     */
    protected fun chunks(): ChunkSource {
        val source = if (config.bufferFactory === BufferFactory.Default) sharedSeatReads else readBufferSource
        return if (config.tls == null) HandleChunks(source, readChunk) else RawChunks(source, readChunk)
    }

    protected fun seated(seat: TcpSeat) {
        this.socket = seat.channel
        this.seat = seat
    }

    override suspend fun remotePort() = (socket.remoteAddressOrNull() as? InetSocketAddress)?.port ?: -1

    override suspend fun read(deadline: Duration): ReadResult =
        offTheAndroidMainThread(onAbandoned = { it.freeIfData() }) { translateRead { readRaw(deadline) } }

    private suspend fun readRaw(deadline: Duration): ReadBuffer {
        if (!isOpen) throw SocketClosedException.General("Socket is closed.")
        tlsHandler?.let { return it.unwrap(deadline) }
        return readMutex.withLock { awaitBytes(deadline) }
    }

    /** A deadline abandons only the wait: what the loop reads meanwhile is the next read's. */
    private suspend fun awaitBytes(deadline: Duration): PlatformBuffer {
        try {
            return seat.read(deadline, ::eof)
        } catch (expired: ReadDeadlineExpired) {
            throw SocketTimeoutException(TimeoutContext.Read(deadline), expired.stall)
        }
    }

    private fun eof(): Throwable = endOfStream("Received -1 from server indicating a socket close.")

    /** TLS's raw read: copies what the seat read into [buffer] (TLS decrypts out of it anyway); the rest stays the seat's. */
    override suspend fun read(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int =
        readMutex.withLock {
            offTheAndroidMainThread {
                val bytes = awaitBytes(timeout)
                val from = (bytes.unwrapFully() as BaseJvmBuffer).byteBuffer
                val into = buffer.byteBuffer
                val n = minOf(into.remaining(), from.remaining())
                val limit = from.limit()
                from.limit(from.position() + n)
                into.put(from)
                from.limit(limit)
                if (from.hasRemaining()) seat.reader.unread(bytes) else seat.chunks.giveBack(bytes)
                n
            }
        }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten =
        offTheAndroidMainThread {
            if (!isOpen) throw SocketClosedException.General("Socket is closed.")
            writeAny(buffer) { jvm -> tlsHandler?.wrap(jvm, deadline) ?: BytesWritten(rawSocketWrite(jvm, deadline)) }
        }

    internal override suspend fun rawSocketWrite(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        if (timeout.isInfinite()) return seat.writer.write(buffer)
        // Destructive like every bounded write here (RFC_WRITE_TIMEOUT_CONTRACT §4): the write capacity is gone.
        return try {
            seat.writeWithin(buffer, timeout)
        } catch (expired: WriteDeadlineExpired) {
            close()
            throw SocketTimeoutException(TimeoutContext.Write(timeout), expired.stall)
        }
    }

    /** The seat first, so a waiting read fails with the close's cause (not the closed channel's), then the channel, whatever the seat did. */
    override suspend fun close() {
        try {
            if (::seat.isInitialized) seat.close()
        } finally {
            // A caller already cancelled (a close in its finally) still closes the channel.
            withContext(NonCancellable) { offTheAndroidMainThread { super.close() } }
        }
    }
}

/** The read buffers of every seat on the default factory: what one connection's read gave back, the next one's takes. */
internal val sharedSeatReads: ReadBufferSource by lazy { ReadBufferSource(TransportConfig()) }

/** Read buffers with a pool handle: a read hands them to its caller, who frees them with `freeNativeMemory()`. */
private class HandleChunks(
    private val source: ReadBufferSource,
    private val size: Int,
) : ChunkSource {
    override fun take(): PlatformBuffer = source.acquire(size)
}

/** Read buffers with no handle, for a seat whose reads never leave the library: each goes back to [source] exactly once. */
private class RawChunks(
    private val source: ReadBufferSource,
    private val size: Int,
) : ChunkSource {
    override fun take(): PlatformBuffer = source.takeRaw(size)

    override fun giveBack(buffer: PlatformBuffer) = source.giveBackRaw(buffer)
}
