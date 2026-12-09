package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.ReadBufferSource
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.ScopedSends
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.internal.io.ChunkReads
import com.ditchoom.socket.internal.io.NotNow
import com.ditchoom.socket.internal.io.OrderedWrites
import com.ditchoom.socket.internal.io.WriteRoute
import com.ditchoom.socket.internal.io.stalled
import com.ditchoom.socket.internal.nio.moveInto
import com.ditchoom.socket.internal.nio.util.remoteAddressOrNull
import com.ditchoom.socket.nio.ByteBufferClientSocket
import com.ditchoom.socket.offTheAndroidMainThread
import com.ditchoom.socket.onAndroidMainThread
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
@OptIn(InternalSocketApi::class)
internal abstract class SeatClientSocket(
    config: TransportConfig,
) : ByteBufferClientSocket<SocketChannel>(config) {
    /** The seat, made once the channel exists: by the connect that won, or at accept. */
    protected lateinit var seat: TcpSeat

    private val readMutex = Mutex()

    /**
     * Where a TLS seat's reads take a buffer. A seat takes one only when the channel has bytes (an inline read, or the
     * loop's readable turn), and a read that finds none gives it straight back, so a waiting connection holds none. With
     * the default factory every seat shares [sharedSeatReads], which keeps at most 64 buffers for the whole process: read
     * memory follows the connections reading, not the connections open. (NIO2 cannot: its read owns a buffer while it
     * waits.)
     *
     * Under TLS no read buffer leaves the library (TLS copies the ciphertext out and the seat keeps what it did not take),
     * so a TLS seat takes raw buffers, with no pool handle: a take and its give-back allocate nothing. A scoped read's
     * plaintext is a raw chunk of the same pool, lent and given back the same way. A plain seat's buffers are as its
     * reads need them ([PlainChunks]).
     */
    protected fun tlsChunks(): ChunkSource = RawChunks(seatReads(), readChunk)

    /** Where a plain seat's reads take a buffer (see [tlsChunks]). */
    protected fun plainChunks(): ChunkSource = PlainChunks(seatReads(), readChunk)

    private fun seatReads() = if (config.bufferFactory === BufferFactory.Default) sharedSeatReads else readBufferSource

    protected fun seated(seat: TcpSeat) {
        this.socket = seat.nio
        this.seat = seat
    }

    override suspend fun remotePort() = (socket.remoteAddressOrNull() as? InetSocketAddress)?.port ?: -1

    final override val scopedReads = ScopedReads(SeatChunks(), unreadBound = config.maxFrameBytes)

    final override val scopedSends = ScopedSends(SeatWrites(), scopedReads)

    private val endOfStream = ::eof

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun read(deadline: Duration): ReadResult = scopedReads.owned { readOwned(deadline) }

    private suspend fun readOwned(deadline: Duration): ReadResult =
        offTheAndroidMainThread(
            onAbandoned = { if (it is ReadResult.Data) scopedReads.keep(it.buffer) },
        ) { translateRead { scopedReads.counted(readRaw(deadline)) } }

    private suspend fun readRaw(deadline: Duration): ReadBuffer {
        if (!isOpen) throw SocketClosedException.General("Socket is closed.")
        tlsHandler?.let { return it.unwrap(deadline, Whose.Callers) }
        return readMutex.withLock {
            seat.chunks.readFor(Whose.Callers)
            seat.chunks.owned(awaitBytes(deadline))
        }
    }

    /** Scoped reads' bytes: the seat's own buffers, with no handle, or what TLS decrypted. */
    private inner class SeatChunks : ChunkReads {
        override fun now(): Any {
            if (!isOpen) return SocketClosedException.General("Socket is closed.")
            if (tlsHandler != null || onAndroidMainThread() || !readMutex.tryLock()) return NotNow
            try {
                seat.chunks.readFor(Whose.Librarys)
                return seat.reader.readNow(endOfStream)
            } finally {
                readMutex.unlock()
            }
        }

        /** Bytes read off the Android main thread for a read cancelled before it got them. */
        private var late: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override suspend fun next(deadline: Duration): ReadResult =
            offTheAndroidMainThread(onAbandoned = { if (it is ReadResult.Data) late = it.buffer }) {
                if (!isOpen) throw SocketClosedException.General("Socket is closed.")
                // TLS's own read, with no call between that would need a frame of its own.
                translateRead { tlsHandler?.unwrap(deadline, Whose.Librarys) ?: lendable(deadline) }
            }

        override fun late(): ReadBuffer = late.also { late = ReadBuffer.EMPTY_BUFFER }

        private suspend fun lendable(deadline: Duration): ReadBuffer =
            readMutex.withLock {
                seat.chunks.readFor(Whose.Librarys)
                awaitBytes(deadline)
            }

        override fun giveBack(bytes: ReadBuffer) {
            val tls = tlsHandler
            when {
                tls != null -> tls.giveBack(bytes)
                bytes is PlatformBuffer -> seat.chunks.giveBack(bytes)
                else -> bytes.freeIfNeeded()
            }
        }
    }

    /** Scoped sends: straight to the seat's writer when the link is free, else as any write. */
    private inner class SeatWrites : WriteRoute {
        private val inOrder = OrderedWrites(this@SeatClientSocket::write)

        override fun now(bytes: ReadBuffer): Any {
            if (!isOpen || tlsHandler != null || onAndroidMainThread()) return NotNow
            val jvm = bytes.unwrapFully()
            return if (jvm is BaseJvmBuffer) seat.writer.writeNow(jvm) else NotNow
        }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) {
            val tls = tlsHandler
            val jvm = bytes.unwrapFully()
            if (tls == null || jvm !is BaseJvmBuffer || onAndroidMainThread()) return inOrder.write(bytes, deadline)
            // What write does with these, with none of the frames it needs for other links and buffers.
            if (!isOpen) throw SocketClosedException.General("Socket is closed.")
            tls.wrap(jvm, deadline)
            if (bytes.hasRemaining()) throw stalled(bytes)
        }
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
                val bytes = seat.reader.takeAheadOr { awaitBytes(timeout) }
                val n = bytes.moveInto(buffer)
                if (bytes.hasRemaining()) seat.reader.unread(bytes) else seat.chunks.giveBack(bytes)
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
internal val sharedSeatReads: ReadBufferSource by lazy { ReadBufferSource(TransportConfig.Default) }
