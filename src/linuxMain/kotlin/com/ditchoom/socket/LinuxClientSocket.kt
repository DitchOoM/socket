package com.ditchoom.socket

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.io.OwnedChunks
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Client socket implementation using io_uring for async I/O with optional OpenSSL TLS.
 *
 * Uses NativeBuffer for true zero-copy I/O - no ByteArray intermediaries.
 * io_uring provides async I/O on Linux 5.1+.
 * Uses IoUringManager for proper completion dispatch.
 */
@OptIn(InternalSocketApi::class, ExperimentalForeignApi::class)
class LinuxClientSocket(
    /** The injected transport configuration, supplied at `allocate(config)` time. */
    private val config: TransportConfig = TransportConfig(),
) : ClientToServerSocket {
    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: TlsHandshake? = null
        private set

    /** Bytes of a recv that completed for a reader cancelled before it resumed; the next read returns them. */
    private val salvage = RecvSalvage()

    private val descriptor = SocketDescriptor(teardown = { freeTls() })

    /** Until the connect race hands a descriptor over, the attempts hold their own: this ends them. */
    private val connect = ConnectUnlessClosed()
    private var link: Link = Link.Plain

    private sealed interface Link {
        data object Plain : Link

        class Tls(
            val client: OpenSslClient,
        ) : Link
    }

    override val isOpen: Boolean get() = descriptor.isOpen

    override val readPolicy: ReadPolicy get() = config.readPolicy

    override val writePolicy: WritePolicy get() = config.writePolicy

    override suspend fun localPort(): Int = descriptor.withOpenNowOr(-1, ::getLocalPort)

    override suspend fun remotePort(): Int = descriptor.withOpenNowOr(-1, ::getRemotePort)

    override suspend fun open(
        port: Int,
        hostname: String?,
    ) {
        val timeout = config.connectTimeout
        val host = hostname ?: "localhost"
        val tlsConfig = config.handshakeTls

        try {
            descriptor.adopt(
                connect.unlessClosed {
                    connectRace(
                        candidates = config.nameResolution.candidatesFor(host),
                        pacing = config.connectPacing,
                        verdict = AttemptVerdict::of,
                        close = { closeSocket(it) },
                    ) { candidate -> connectCandidate(candidate, port, timeout) }
                },
            )
            if (tlsConfig != null) {
                descriptor.withOpen { fd ->
                    val client = OpenSslClient(tlsConfig) { lane, want, within -> waitForPoll(fd, lane, want, within) }
                    link = Link.Tls(client)
                    handshake = client.handshake(fd, host, timeout)
                }
            }
        } catch (e: Exception) {
            closeInternal()
            throw e
        }
    }

    /** One connect attempt to a resolved literal: the connected descriptor on success, closed again on failure. */
    private suspend fun connectCandidate(
        candidate: ResolvedAddress,
        port: Int,
        timeout: Duration,
    ): Int =
        withSocketTo(candidate, port, config.io) { fd, address, length ->
            connectWithIoUring(fd, address, length, timeout)
            fd
        }

    private suspend fun connectWithIoUring(
        fd: Int,
        addr: CPointer<sockaddr>,
        addrLen: socklen_t,
        timeout: Duration,
    ) {
        val result =
            IoUringManager.submitAndWait(timeout) { sqe, _ ->
                io_uring_prep_connect(sqe, fd, addr, addrLen)
            }

        if (result < 0) {
            throw mapErrnoToException(-result, "connect")
        }
    }

    /** TLS's wait for its socket: an io_uring poll. */
    private suspend fun waitForPoll(
        fd: Int,
        lane: SocketDescriptor.Lane,
        want: TlsWant,
        within: Duration,
    ): TlsWaited {
        if (within.isNegative()) return TlsWaited.TimedOut
        val events = if (want == TlsWant.Readable) POLLIN else POLLOUT
        val result = descriptor.submit(fd, lane, within) { sqe, open -> io_uring_prep_poll_add(sqe, open, events.toUInt()) }
        if (result >= 0) return TlsWaited.Ready
        return when (-result) {
            ETIME, ETIMEDOUT -> TlsWaited.TimedOut
            // A close cancels a parked poll: the socket is closed, not its handshake failed.
            ECANCELED, EBADF -> throw SocketClosedException.General("Socket is closed")
            else -> throw SSLHandshakeFailedException(Exception("Poll failed: ${strerror(-result)?.toKString()}"))
        }
    }

    @InternalSocketApi
    override val scopedReads = ScopedReads(OwnedChunks(::readOwned))

    @InternalSocketApi
    override val scopedSends = ScopedSends(LinuxWrites(::write) { if (link is Link.Tls) LinuxLink.Tls else LinuxLink.Plain }, scopedReads)

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun read(deadline: Duration): ReadResult = scopedReads.owned { readOwned(deadline) }

    private suspend fun readOwned(deadline: Duration): ReadResult = translateRead { readRaw(deadline) }

    private suspend fun readRaw(deadline: Duration): ReadBuffer = descriptor.withOpen { fd -> readOpen(fd, deadline) }

    private suspend fun readOpen(
        fd: Int,
        deadline: Duration,
    ): ReadBuffer {
        (salvage.take() as? Salvaged.Held)?.let { return it.buffer }
        // Allocate buffer with native memory for zero-copy io_uring read
        // One read's size is IoTuning.readBufferSize, never SO_RCVBUF: a waiting read holds it.
        val bufferSize = config.io.readBufferSize
        val buffer = config.bufferFactory.allocate(bufferSize)

        try {
            // Get native memory pointer
            val nativeAccess = buffer.nativeMemoryAccess
            if (nativeAccess != null) {
                val ptr = nativeAccess.nativeAddress.toCPointer<ByteVar>()!!
                val bytesRead = receive(fd, ptr, bufferSize, deadline, buffer)

                return when {
                    bytesRead > 0 -> {
                        buffer.position(bytesRead)
                        buffer.resetForRead()
                        buffer
                    }
                    // The peer's end ends reads only: this side may still write, until it closes.
                    bytesRead == 0 -> throw SocketClosedException.EndOfStream()
                    else -> handleReadError(-bytesRead)
                }
            }

            // Fallback for managed memory
            val managedAccess = buffer.managedMemoryAccess
            if (managedAccess != null) {
                val array = managedAccess.backingArray
                val bytesRead =
                    array.usePinned { pinned ->
                        receive(fd, pinned.addressOf(0), bufferSize, deadline, buffer)
                    }

                return when {
                    bytesRead > 0 -> {
                        buffer.position(bytesRead)
                        buffer.resetForRead()
                        buffer
                    }
                    // The peer's end ends reads only: this side may still write, until it closes.
                    bytesRead == 0 -> throw SocketClosedException.EndOfStream()
                    else -> handleReadError(-bytesRead)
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

    private suspend fun receive(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        deadline: Duration,
        buffer: PlatformBuffer,
    ): Int =
        when (val over = link) {
            Link.Plain -> readWithIoUring(fd, ptr, size, deadline, buffer)
            is Link.Tls -> over.client.read(ptr, size, deadline)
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

    private fun readTimeout(deadline: Duration) = SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)

    private fun handleReadError(errorCode: Int): Nothing {
        val ex = mapErrnoToException(errorCode, "recv")
        if (ex is SocketClosedException) closeInternal()
        throw ex
    }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten =
        when (val over = link) {
            Link.Plain -> writePacked(buffer, deadline)
            is Link.Tls -> descriptor.withOpen { BytesWritten(over.client.write(buffer, deadline)) }
        }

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

    /** Ends our direction after every byte written: close_notify first under TLS, then a FIN. Reads go on. */
    internal suspend fun shutdownWrite(): WriteShutdown =
        descriptor.withOpen { fd ->
            when (val over = link) {
                Link.Plain -> Unit
                is Link.Tls -> over.client.sendCloseNotify()
            }
            if (platform.posix.shutdown(fd, platform.posix.SHUT_WR) != 0) throwSocketException("shutdown")
            WriteShutdown.Sent
        }

    /**
     * Refuses further reads and writes and cancels any parked one at once — closing the descriptor alone
     * does not wake a parked recv on Linux ARM64 (issue #83) — and ends a connect still in flight. The
     * descriptor, and the TLS state with it, goes when the last read or write still inside lets go of it.
     */
    private fun closeInternal() {
        descriptor.close()
        connect.close()
    }

    /** Run by [descriptor] exactly once, while the descriptor is open and no read or write is using it. */
    private fun freeTls() {
        salvage.discard()
        when (val over = link) {
            Link.Plain -> Unit
            is Link.Tls -> over.client.free()
        }
    }

    override suspend fun close() {
        scopedReads.close()
        closeInternal()
        if (packer.isInitialized()) packer.value.close(SocketClosedException.General("Socket is closed"))
    }

    /**
     * Test hook: user_data of the recv currently parked in io_uring, or 0 if no read is
     * in flight. Lets a deterministic test wait until a read is observably parked before
     * racing close() against it (issue #83) instead of guessing with a fixed delay.
     */
    internal fun parkedReadUserDataForTest(): Long = descriptor.inFlight(SocketDescriptor.Lane.Read)
}
