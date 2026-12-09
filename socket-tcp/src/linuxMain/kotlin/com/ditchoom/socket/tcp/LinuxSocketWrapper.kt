package com.ditchoom.socket.tcp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.ReadBufferSource
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.ScopedSends
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketIOException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.Tls
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.io.OrderedWrites
import com.ditchoom.socket.io.OwnedChunks
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Base socket wrapper using io_uring for async I/O on Linux.
 *
 * Provides true zero-copy read/write operations using PlatformBuffer with native memory.
 * Uses IoUringManager for proper completion dispatch, ensuring concurrent operations
 * on multiple sockets don't interfere with each other.
 */
@OptIn(InternalSocketApi::class, ExperimentalForeignApi::class)
open class LinuxSocketWrapper : ClientSocket {
    /**
     * The injected transport configuration. Server-accepted sockets inherit the default until
     * a config is applied via [configure]; buffer allocation and read/write policy both read
     * from here rather than from a mutable per-socket property.
     */
    protected var config: TransportConfig = TransportConfig.Default

    override val tls: Tls get() = Tls.None

    /**
     * Single per-connection source of io_uring receive buffers — a pool over [config]'s buffer factory
     * so `readRaw` reuses buffers instead of allocating a fresh GC-reclaimed one per read (see
     * [ReadBufferSource]). Lazy so it captures the [config] applied at open/configure time.
     */
    protected val readBufferSource: ReadBufferSource by lazy { ReadBufferSource(config) }

    /** Bytes of a recv that completed for a reader cancelled before it resumed; the next read returns them. */
    private val salvage = RecvSalvage()

    private val descriptor = SocketDescriptor(teardown = { salvage.discard() })

    /** Makes an accepted connection's descriptor this socket's. */
    internal fun adopt(fd: Int) {
        descriptor.adopt(fd)
    }

    override val isOpen: Boolean get() = descriptor.isOpen

    override val readPolicy: ReadPolicy get() = config.readPolicy
    override val maxFrameBytes: Int get() = config.maxFrameBytes

    override val writePolicy: WritePolicy get() = config.writePolicy

    /** Apply a [TransportConfig] to a server-accepted socket. */
    internal fun configure(config: TransportConfig) {
        this.config = config
        linkReads.mostUnused = config.maxFrameBytes
    }

    override suspend fun localPort(): Int = descriptor.withOpenNowOr(-1, ::getLocalPort)

    override suspend fun remotePort(): Int = descriptor.withOpenNowOr(-1, ::getRemotePort)

    private val linkReads = ScopedReads(OwnedChunks(::readForScopes), unreadBound = config.maxFrameBytes)

    @InternalSocketApi
    override val scopedReads: ScopedReads get() = linkReads

    @InternalSocketApi
    override val scopedSends: ScopedSends = ScopedSends(OrderedWrites(::write), linkReads)

    /** Scoped reads' bytes: counted by the scoped reads themselves as they arrive. */
    private suspend fun readForScopes(deadline: Duration): ReadResult = translateRead { readRaw(deadline) }

    private suspend fun readRaw(deadline: Duration): ReadBuffer = descriptor.withOpen { fd -> readOpen(fd, deadline) }

    private suspend fun readOpen(
        fd: Int,
        deadline: Duration,
    ): ReadBuffer {
        (salvage.take() as? Salvaged.Held)?.let { return it.buffer }
        // Allocate buffer with native memory for zero-copy io_uring read
        // One read's size is IoTuning.readBufferSize, never SO_RCVBUF: a waiting read holds it.
        val bufferSize = config.io.readBufferSize
        val buffer = readBufferSource.acquire(bufferSize)

        try {
            // Get native memory pointer
            val nativeAccess = buffer.nativeMemoryAccess
            if (nativeAccess != null) {
                val ptr = nativeAccess.nativeAddress.toCPointer<ByteVar>()!!
                val bytesRead = readWithIoUring(fd, ptr, bufferSize, deadline, buffer)

                return when {
                    bytesRead > 0 -> {
                        buffer.position(bytesRead)
                        buffer.resetForRead()
                        buffer
                    }
                    // The peer's end ends reads only: this side may still write, until it closes.
                    bytesRead == 0 -> throw SocketClosedException.EndOfStream()
                    else -> {
                        handleReadError(-bytesRead)
                    }
                }
            }

            // Fallback for managed memory (shouldn't happen with Direct allocation on native)
            val managedAccess = buffer.managedMemoryAccess
            if (managedAccess != null) {
                val array = managedAccess.backingArray
                val bytesRead =
                    array.usePinned { pinned ->
                        readWithIoUring(fd, pinned.addressOf(0), bufferSize, deadline, buffer)
                    }

                return when {
                    bytesRead > 0 -> {
                        buffer.position(bytesRead)
                        buffer.resetForRead()
                        buffer
                    }
                    // The peer's end ends reads only: this side may still write, until it closes.
                    bytesRead == 0 -> throw SocketClosedException.EndOfStream()
                    else -> {
                        handleReadError(-bytesRead)
                    }
                }
            }

            throw SocketIOException("Buffer has no accessible memory for io_uring read")
        } catch (e: CancellationException) {
            // Safe to free: submitAndWait ensures the kernel is done with the buffer. Unless the recv completed
            // with bytes anyway: those are out of the socket, so the next read returns them.
            if (!salvage.isHolding(buffer)) buffer.freeNativeMemory()
            throw e
        }
    }

    private val fairness = DirectReadFairness()

    /** Bytes already buffered come back on this thread; only an empty socket waits through io_uring. */
    private suspend fun readWithIoUring(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        buffer: PlatformBuffer,
    ): Int {
        if (fairness.yieldDue()) yield()
        val now = recvNow(fd, ptr, size)
        if (now != NOTHING_BUFFERED) return now
        fairness.waited()
        return waitForRecv(fd, ptr, size, timeout, buffer)
    }

    private suspend fun waitForRecv(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        buffer: PlatformBuffer,
    ): Int =
        descriptor.submit(
            fd,
            SocketDescriptor.Lane.Read,
            timeout,
            abandoned = { received -> if (received > 0) salvage.hold(buffer, received) },
        ) { sqe, open ->
            io_uring_prep_recv(sqe, open, ptr, size.convert(), 0)
        }

    private fun handleReadError(errorCode: Int): Nothing {
        val ex = mapErrnoToException(errorCode, "recv")
        if (ex is SocketClosedException) closeInternal()
        throw ex
    }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = writePacked(buffer, deadline)

    /**
     * Plain writes on this socket: one goes out at once when the socket is free, and writes that arrive while one is
     * in flight leave together in one gathering `sendmsg` (opportunistic packing). Every byte of [buffer] is written.
     */
    private val packer: Lazy<PackingWriter> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sink = IoUringGatherSink(descriptor, ::closeInternal)
            PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
        }

    private suspend fun writePacked(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten {
        if (!descriptor.isOpen) throw SocketClosedException.General("Socket is closed")
        val written =
            if (deadline.isInfinite()) {
                packer.value.write(buffer)
            } else {
                // An opt-in Bounded(d) write that blows its deadline is DESTRUCTIVE (RFC_WRITE_TIMEOUT_CONTRACT §4).
                when (val waited = withinDeadline(deadline) { packer.value.write(buffer) }) {
                    is WithinDeadline.Completed -> waited.value
                    WithinDeadline.Expired -> {
                        closeInternal()
                        throw SocketTimeoutException(TimeoutContext.Write(deadline), LocalStall.Unsupported)
                    }
                }
            }
        // Moved by the caller that owns the buffer again, only once its bytes were sent.
        buffer.position(buffer.position() + written)
        return BytesWritten(written)
    }

    /** Ends our direction with a FIN after every byte written; reads go on. */
    internal suspend fun shutdownWrite(): WriteShutdown =
        descriptor.withOpen { fd ->
            if (platform.posix.shutdown(fd, platform.posix.SHUT_WR) != 0) throwSocketException("shutdown")
            WriteShutdown.Sent
        }

    /** Refuses further reads and writes and cancels any parked one; the last one out closes the descriptor. */
    private fun closeInternal() {
        descriptor.close()
    }

    override suspend fun close() {
        scopedReads.close()
        closeInternal()
        if (packer.isInitialized()) packer.value.close(SocketClosedException.General("Socket is closed"))
    }
}
