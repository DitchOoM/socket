@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.Deadline
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.loop.uring.expiryAfter
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.*
import kotlinx.coroutines.yield
import platform.posix.close
import platform.posix.ioctl
import kotlin.time.Duration

/**
 * Base socket wrapper using io_uring for async I/O on Linux.
 *
 * Provides true zero-copy read/write operations using PlatformBuffer with native memory.
 * Uses IoUringManager for proper completion dispatch, ensuring concurrent operations
 * on multiple sockets don't interfere with each other.
 */
@OptIn(InternalSocketApi::class, ExperimentalForeignApi::class)
internal class LinuxSocketWrapper(
    /** The injected transport configuration, fixed for the socket's life: its reads keep the clock and the memory they were made with. */
    private val config: TcpConfig = TcpConfig.Default,
) : TcpConnection,
    KernelAcks {
    override val tls: Tls get() = Tls.None

    /**
     * Single per-connection source of io_uring receive buffers — a pool over [config]'s buffer factory
     * so `readRaw` reuses buffers instead of allocating a fresh GC-reclaimed one per read (see
     * [ReadBufferSource]).
     */
    private val ownReads = lazy { ReadBufferSource(config) }
    private val readBufferSource: ReadBufferSource by ownReads

    /** Bytes of a recv that completed for a reader cancelled before it resumed; the next read returns them. */
    private val salvage = RecvSalvage { readBufferSource.giveBack(it) }

    /** What the next read has room for: the configured read size while reads fit it, up to twice that when they fill it. */
    private val readSizing: AdaptiveReadSize by lazy { AdaptiveReadSize(config.io.readBufferSize) }

    private val descriptor = SocketDescriptor(teardown = { salvage.discard() })

    /** Makes an accepted connection's descriptor this socket's. */
    internal fun adopt(fd: Int) {
        descriptor.adopt(fd)
    }

    /** Runs [block] with this socket's descriptor while it cannot be closed under it: for tests that read the descriptor's own state. */
    internal fun <T> withDescriptorNow(block: (fd: Int) -> T): T = descriptor.withOpenNow(block)

    /** What the kernel's send queue holds that the peer has not acknowledged (`SIOCOUTQ`), now; negative when the descriptor is closed or unreadable. */
    override fun unackedBytes(): Long =
        try {
            withDescriptorNow { fd ->
                memScoped {
                    val queued = alloc<IntVar>()
                    if (ioctl(fd, SIOCOUTQ_REQUEST.convert(), queued.ptr) == 0) queued.value.toLong() else -1L
                }
            }
        } catch (_: Throwable) {
            -1L
        }

    override val isOpen: Boolean get() = descriptor.isOpen

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes

    override val writePolicy: Deadline get() = config.writePolicy

    override suspend fun localPort(): ConnectionPort = connectionPortOf(descriptor.withOpenNowOr(0, ::getLocalPort))

    override suspend fun remotePort(): ConnectionPort = connectionPortOf(descriptor.withOpenNowOr(0, ::getRemotePort))

    private val chunks = OwnedChunks(::readForScopes, arrivals = true) { readBufferSource.giveBack(it) }
    private val linkReads =
        TcpReads(
            chunks,
            Leases,
            config.maxFrameBytes,
            config.clocks.monotonic,
            config.bufferFactory,
        ).also { it.limitUnavailable(NoLimitReason.LinuxNative) }

    @InternalSocketApi
    override val scopedReads: ScopedReads get() = linkReads

    @InternalSocketApi
    override val scopedSends: ScopedSends =
        ScopedSends(
            OrderedWrites(::writeAvailable, { buffers, deadline -> gathered(buffers, deadline) }, ::packerNow),
            linkReads,
            { config.sendBudget },
        ) { config.bufferFactory }

    /** Scoped reads' bytes: counted by the scoped reads themselves as they arrive. */
    private suspend fun readForScopes(deadline: Duration): Outcome<ReadBuffer> = translateRead { readRaw(deadline) }

    private suspend fun readRaw(deadline: Duration): ReadBuffer = descriptor.withOpen { fd -> readOpen(fd, deadline) }

    private suspend fun readOpen(
        fd: Int,
        deadline: Duration,
    ): ReadBuffer {
        (salvage.take() as? Salvaged.Held)?.let { return it.buffer }
        // Allocate buffer with native memory for zero-copy io_uring read
        // One read's size is IoTuning.readBufferSize, never SO_RCVBUF: a waiting read holds it.
        val readSize = readSizing.size
        val bufferSize = readSize.toIntClamped()
        val buffer = readBufferSource.acquire(readSize)

        try {
            // Receives into the buffer's own memory, so one without it is refused: a staged copy would take the bytes
            // and drop them.
            if (buffer.nativeMemoryAccess == null && buffer.managedMemoryAccess == null) {
                throw TransportException(IoFault.BufferNotAddressable)
            }
            val bytesRead =
                buffer.withNativeAddress { address, _ ->
                    readWithIoUring(fd, address.toCPointer<ByteVar>()!!, bufferSize, deadline, buffer)
                }

            // The peer's end ends reads only: this side may still write, until it closes.
            if (bytesRead == 0) throw streamEnd.read(fd)
            readSizing.observe(bytesRead)
            buffer.position(bytesRead)
            buffer.resetForRead()
            return buffer
        } catch (e: Throwable) {
            // However the read ends without bytes for the caller: cancelled, the peer's end (0 bytes), an error or a deadline. Safe to
            // free: submitAndWait ensures the kernel is done with the buffer. Unless the recv completed with bytes anyway: those are
            // out of the socket, so the next read returns them.
            if (!salvage.isHolding(buffer)) readBufferSource.giveBack(buffer)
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
        if (now >= 0) return now
        when (val answer = StreamAnswer.of(-now)) {
            is StreamAnswer.Ended -> endedBy(answer)
            is StreamAnswer.Again -> Unit
        }
        fairness.waited()
        return waitForRecv(fd, ptr, size, timeout, buffer)
    }

    private suspend fun waitForRecv(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        buffer: PlatformBuffer,
    ): Int {
        val until = expiryAfter(timeout, config.clocks.marks)
        return descriptor.receiveAgain(
            fd,
            until,
            // Our deadline, not the kernel's ETIMEDOUT (TCP giving up on the peer, which is an errno): the read's own timeout leaf.
            expired = { throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported)) },
            ended = ::endedBy,
        ) {
            descriptor.submit(
                fd,
                SocketDescriptor.Lane.Read,
                until,
                abandoned = { received -> if (received > 0) salvage.hold(buffer, received) },
                // The ring's thread has the bytes: a receive parked for a small whole frame has it decoded here, before it is resumed.
                onCompleted = { received -> chunks.arrivedIn(buffer, received) },
            ) { sqe, open ->
                io_uring_prep_recv(sqe, open, ptr, size.convert(), 0)
            }
        }
    }

    /** The receive ended the reads: throws what [answer] means. */
    private fun endedBy(answer: StreamAnswer.Ended): Nothing {
        val failure = receiveFailure(answer)
        if (failure.failure is TransportFailure.Closed) closeInternal()
        throw failure
    }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = writePacked(buffer, deadline)

    /** The buffers go in one gather: one `sendmsg` with an iovec each, and a short send resumes at the exact byte. */
    override suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten> {
        if (buffers.size < 2) return super.writeGathered(buffers, deadline)
        val written = gathered(buffers, deadline)
        afterMessage()
        return written
    }

    /** [writeGathered] without the turn that comes after a message: inlined, so that neither it nor a verb's send has a continuation more. */
    private suspend inline fun gathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten> {
        if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
        val written = packer.value.writeGroupWithin(buffers, deadline, config.clocks.monotonic)
        if (written < 0) {
            // Nothing of the write left (WRITE_EXPIRED_UNSENT): the link goes on; else part may be out and it ends.
            if (written == WRITE_EXPIRED) cutLink()
            throw TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported))
        }
        buffers.movedPastWritten()
        return Outcome.ok(BytesWritten(written))
    }

    /** The writer for runs of codec writes: the descriptor's, while it is open. */
    private fun packerNow(): PackingWriter? = if (descriptor.isOpen) packer.value else null

    /**
     * Plain writes on this socket: one goes out at once when the socket is free, and writes that arrive while one is
     * in flight leave together in one gathering `sendmsg` (opportunistic packing). Every byte of [buffer] is written.
     */
    private val packer: Lazy<PackingWriter> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sink =
                IoUringGatherSink(
                    descriptor,
                    copies = config.bufferFactory,
                    ourDirection = ourDirection,
                    ends = streamEnd.told,
                    closeLink = ::cutLink,
                )
            PackingWriter(sink, WriteCounting.tally("linux-uring")) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
        }

    private suspend fun writePacked(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
        // An opt-in Bounded(d) write that blows its deadline is DESTRUCTIVE (RFC_WRITE_TIMEOUT_CONTRACT §4). A socket that
        // takes the bytes at once (the inline non-blocking send) answers with nothing armed.
        val written = packer.value.writeWithin(buffer, deadline, config.clocks.monotonic)
        if (written < 0) {
            // Nothing of the write left (WRITE_EXPIRED_UNSENT): the link goes on; else part may be out and it ends.
            if (written == WRITE_EXPIRED) cutLink()
            throw TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported))
        }
        // Moved by the caller that owns the buffer again, only once its bytes were sent.
        buffer.position(buffer.position() + written)
        return WriteResult.Wrote.of(written, buffer.remaining())
    }

    /** Ends our direction with a FIN after every byte written; reads go on. */
    override suspend fun closeWrite(): Outcome<Unit> =
        endingOurDirection(writesLeft = { packerNow()?.endWrites() }) {
            ourDirection.endWith(abort = ::closeInternal) { begins ->
                begins()
                descriptor.withOpen { fd ->
                    if (platform.posix.shutdown(fd, platform.posix.SHUT_WR) != 0) throwSocketException("shutdown")
                }
            }
        }

    /** How the peer's bytes ended, told by whichever of this socket's plain sends and receives learned it first. */
    private val streamEnd = LinuxStreamEnd()

    /** Whether this side ended its own direction ([closeWrite]). */
    private val ourDirection = OurDirection()

    /** The end of this connection's memory: what its own read pool keeps goes back to the factory, and a buffer still out is freed when it comes back. */
    private fun releaseBuffers() {
        if (ownReads.isInitialized()) ownReads.value.close()
    }

    /** Refuses further reads and writes and cancels any parked one; the last one out closes the descriptor. */
    private fun closeInternal() {
        descriptor.close()
    }

    override suspend fun close() {
        descriptor.askClose()
        // Codec writes still owed leave first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) { closeNow() }
    }

    /**
     * The goodbye: after everything written, and all of a message with a part out ([finishWithin]), the FIN, then what the
     * peer still sends is read and dropped on the ring until its end or [goodbyeLimit] on the config's clock, and only then the
     * descriptor closes. A close with bytes the peer sent unread would otherwise reset the connection, and a reset lets the
     * peer's stack throw away what it has not read. [abort] still resets.
     */
    private suspend fun closeNow() {
        scopedSends.close()
        val limit = goodbyeLimit(writePolicy)
        val until = expiryAfter(limit, config.clocks.marks)
        try {
            if (packer.isInitialized()) packer.value.finishWithin(limit, config.clocks.monotonic, ::cutLink)
        } finally {
            descriptor.closeGracefully(until)
            releaseBuffers()
            // Told last: the end, then what the connection still holds once its pools gave their memory back.
            scopedReads.close()
            if (packer.isInitialized()) packer.value.close(TransportException(ClosedFault.Closed))
        }
    }

    /** A write stopped with a part of its message out: the connection is reset, since a FIN would tell the peer that the part is all. */
    private fun cutLink() = descriptor.abort()

    /** Resets the connection (see [TcpConnection.abort]): the descriptor lingers zero, then closes as [close] does. */
    override fun abort() {
        scopedReads.askedClose(CloseWaits.Immediate)
        scopedSends.close()
        descriptor.abort()
        releaseBuffers()
        scopedReads.close()
        if (packer.isInitialized()) packer.value.close(TransportException(ClosedFault.Closed))
    }
}
