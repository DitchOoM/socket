@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.Begins
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.chunk.erased
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.io.startOwed
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.after
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.CiphertextRoom
import com.ditchoom.tcp.FeedPort
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.LoopReceivable
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.TcpReceiving
import com.ditchoom.tcp.WRITE_EXPIRED
import com.ditchoom.tcp.endWrites
import com.ditchoom.tcp.internal.nio.moveInto
import com.ditchoom.tcp.internal.nio.util.remoteAddressOrNull
import com.ditchoom.tcp.movedPastWritten
import com.ditchoom.tcp.nio.ByteBufferTcpConnection
import com.ditchoom.tcp.notTaken
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.tcp.onAndroidMainThread
import com.ditchoom.tcp.translateRead
import com.ditchoom.tcp.writeGroupInOrder
import com.ditchoom.tcp.writeGroupWithin
import com.ditchoom.tcp.writeInOrder
import com.ditchoom.tcp.writeStagedWithin
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.closeGracefully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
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
internal abstract class SeatTcpConnection(
    config: TcpConfig,
    /** False reads in the configured room always (for a test that counts what one read of a known size allocates). */
    private val adaptiveReads: Boolean = true,
) : ByteBufferTcpConnection<SocketChannel>(config),
    LoopReceivable {
    /** The seat, made once the channel exists: by the connect that won, or at accept. */
    protected lateinit var seat: TcpSeat

    private val readMutex = Mutex()

    /** True once a receiver took the connection's reads for good: the read mutex stays held, and any read fails. */
    @Volatile
    private var receiving = false

    /**
     * Where a TLS seat's reads take a buffer. A seat takes one only when the channel has bytes (an inline read, or the
     * loop's readable turn), and a read that finds none gives it straight back, so a waiting connection holds none. With
     * the default factory every seat shares [sharedSeatReads], which keeps at most 64 buffers for the whole process: read
     * memory follows the connections reading, not the connections open. (NIO2 cannot: its read owns a buffer while it
     * waits.)
     *
     * Under TLS no read buffer leaves the library (TLS copies the ciphertext out and the seat keeps what it did not take),
     * so a TLS seat takes raw buffers, with no pool handle: a take and its give-back allocate nothing. A scoped read's
     * plaintext is a raw chunk of the same pool, lent and given back the same way. So are a plain seat's
     * buffers ([plainChunks]).
     *
     * TLS reads stay at the configured room: SSLEngine consumes one record (at most 16 KiB) a call, so a larger room buys
     * no fewer reads, and measured 12-13 a 256 KiB TLS message was 22% slower with the doubled room.
     */
    protected fun tlsChunks(): ChunkSource = RawChunks(seatReads(), AdaptiveReadSize(readChunk.bytes, readChunk.bytes))

    /** Where a plain seat's reads take a buffer (see [tlsChunks]). */
    protected fun plainChunks(): ChunkSource = RawChunks(seatReads(), readSizing())

    private fun readSizing() = if (adaptiveReads) AdaptiveReadSize(readChunk.bytes) else AdaptiveReadSize(readChunk.bytes, readChunk.bytes)

    private fun seatReads() = if (config.bufferFactory === TcpConfig.Default.bufferFactory) sharedSeatReads else readBufferSource

    protected fun seated(seat: TcpSeat) {
        this.socket = seat.nio
        this.seat = seat
        seat.lateTell = scopedReads
        seat.handoffs = scopedReads
    }

    /** The connection's channel, for a test that must know what the kernel holds for it. */
    internal val nioChannel: SocketChannel get() = socket

    override suspend fun remotePort() = (socket.remoteAddressOrNull() as? InetSocketAddress)?.port ?: -1

    final override val scopedReads = TcpReads(SeatChunks(), Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory)

    final override val scopedSends = ScopedSends(SeatWrites(), scopedReads, { config.sendBudget }) { config.bufferFactory }

    private val endOfStream: () -> Throwable = { eof() }

    /** Scoped reads' bytes: the seat's own buffers, with no handle, or what TLS decrypted. */
    private inner class SeatChunks : ChunkReads {
        override fun now(): Any {
            if (!isOpen) return TransportException(ClosedFault.Closed)
            if (tlsHandler != null || onAndroidMainThread() || !readMutex.tryLock()) return NotNow
            try {
                return seat.reader.readNow(endOfStream)
            } finally {
                readMutex.unlock()
            }
        }

        // The loop decodes for a receive only on a plain link: TLS reads in the caller's own turn.
        override val placesFrames: Boolean get() = tlsHandler == null

        override fun placing(ask: LoopFrameAsk?) = seat.reader.placing(if (tlsHandler == null) ask else null)

        /** Bytes read off the Android main thread for a read cancelled before it got them. */
        private var late: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override suspend fun next(deadline: Duration): Any =
            offTheAndroidMainThread<Any>(onAbandoned = { abandoned -> if (abandoned is ReadBuffer) late = abandoned }) {
                if (!isOpen) throw TransportException(ClosedFault.Closed)
                // TLS's own read, with no call between that would need a frame of its own.
                translateRead { tlsHandler?.unwrap(deadline) ?: lendable(deadline) }.erased()
            }

        override fun late(): ReadBuffer = late.also { late = ReadBuffer.EMPTY_BUFFER }

        private suspend fun lendable(deadline: Duration): ReadBuffer {
            // A receiver has the connection for good (see [installOnLoop]): the mutex is its, and no read waits behind it.
            if (receiving) throw ReadInProgress()
            return readMutex.withLock {
                awaitBytes(deadline)
            }
        }

        override fun giveBack(bytes: ReadBuffer) {
            val tls = tlsHandler
            when {
                tls != null -> tls.giveBack(bytes)
                bytes is PlatformBuffer -> seat.chunks.giveBack(bytes)
                else -> bytes.freeIfNeeded()
            }
        }

        // Kept past a read's block: the seat's own pooled chunk as it is, or a raw read buffer moved into one (one copy).
        // TLS plaintext stays with its handler, which reuses it: the reader copies it.
        override fun handOver(bytes: ReadBuffer): ByteSegments? =
            if (tlsHandler == null && bytes is PlatformBuffer) byteSegmentsOfChunk(seat.chunks.owned(bytes)) else null
    }

    /** Scoped sends: straight to the seat's writer when the link is free, else as any write. */
    private inner class SeatWrites : WriteRoute {
        override fun now(bytes: ReadBuffer): Any {
            if (!isOpen || tlsHandler != null || onAndroidMainThread()) return NotNow
            val jvm = bytes.unwrapFully()
            return if (jvm is BaseJvmBuffer) seat.writer.writeNow(jvm) else NotNow
        }

        override fun nowGroup(buffers: List<ReadBuffer>): Any {
            if (!isOpen || tlsHandler != null || onAndroidMainThread() || !::seat.isInitialized) return NotNow
            return if (areDirect(buffers)) seat.writer.writeGroupNow(unwrapped(buffers)) else NotNow
        }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = writeGroupInOrder(deadline) { writeGathered(buffers, deadline) }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) {
            val tls = tlsHandler
            val jvm = bytes.unwrapFully()
            if (tls == null ||
                jvm !is BaseJvmBuffer ||
                onAndroidMainThread()
            ) {
                return writeInOrder(bytes, deadline) { writeAvailable(bytes, deadline) }
            }
            // What write does with these, with none of the frames it needs for other links and buffers.
            if (!isOpen) throw TransportException(ClosedFault.Closed)
            tls.wrap(jvm, deadline)
            if (bytes.hasRemaining()) throw notTaken(deadline)
        }
    }

    // ---- receiveFrames, run on the loop ----

    /** The feed's side on the loop: a pass's replies leave in one write at the end of the pass, with no hop. */
    final override val port: FeedPort =
        object : FeedPort {
            override fun resumeReading() = seat.resumePush()

            override fun giveBack(chunk: PlatformBuffer) = seat.giveBackKept(chunk)

            override fun onLoopThread(): Boolean = seat.onLoopThread()

            override fun runOnLoop(block: Runnable) = seat.runOnLoop(block)

            override fun sendNow(
                bytes: PlatformBuffer,
                done: Runnable,
            ): Boolean {
                val jvm = bytes.unwrapFully() as? BaseJvmBuffer
                if (jvm == null || !isOpen) {
                    done.run()
                    return true
                }
                when (val now = seat.writer.writeNow(jvm)) {
                    Unit -> return true
                    is Throwable -> {
                        abort()
                        return true
                    }
                    else -> {
                        // The socket took part of it, or the link is busy: the rest goes out from a worker, and the queue waits for it.
                        CoroutineScope(Dispatchers.IO).startOwed(begins = Begins.WhileActive, work = {
                            try {
                                if (now is NowWrite) now.await() else seat.writer.write(jvm)
                            } catch (e: Throwable) {
                                abort()
                            }
                        }) { done.run() }
                        return false
                    }
                }
            }

            override suspend fun write(
                queued: PlatformBuffer?,
                bytes: ReadBuffer,
            ) {
                if (!isOpen) throw TransportException(ClosedFault.Closed)
                val first = queued?.unwrapFully()
                val second = bytes.unwrapFully()
                if (second !is BaseJvmBuffer || (first != null && first !is BaseJvmBuffer)) {
                    // Memory the channel cannot take as it is: written one after the other, in order.
                    if (queued != null) this@SeatTcpConnection.write(queued)
                    this@SeatTcpConnection.write(bytes)
                    return
                }
                if (first == null) return writeAlone(second)
                val group = listOf<ReadBuffer>(first, second)
                when (val now = seat.writer.writeGroupNow(group)) {
                    Unit -> return
                    is Throwable -> throw now
                    is NowWrite -> now.await()
                    else -> seat.writer.writeGroupWithin(group, Duration.INFINITE, config.clocks.monotonic)
                }
            }

            private suspend fun writeAlone(jvm: BaseJvmBuffer) {
                when (val now = seat.writer.writeNow(jvm)) {
                    Unit -> return
                    is Throwable -> throw now
                    is NowWrite -> now.await()
                    else -> seat.writer.write(jvm)
                }
            }
        }

    override fun installOnLoop(receiver: FrameFeed<*>): TcpReceiving {
        if (!isOpen) return TcpReceiving.NotReceiving.Ended(End.WeClosed(com.ditchoom.outcome.EndCode.None))
        // TLS decrypts in the reader's own turn: no loop to hand it to. A worker runs the same callback.
        if (tlsHandler != null || !::seat.isInitialized || onAndroidMainThread()) return receiver.runOnWorkers(this)
        if (!readMutex.tryLock()) return TcpReceiving.NotReceiving.AlreadyReading
        receiver.attach(port)
        return when (val installed = seat.push(receiver, PushEnds { state -> receiver.onEnd(endOf(state)) })) {
            PushInstall.Installed -> {
                receiving = true
                TcpReceiving.Receiving
            }
            PushInstall.Busy -> {
                readMutex.unlock()
                TcpReceiving.NotReceiving.AlreadyReading
            }
            is PushInstall.Over -> {
                readMutex.unlock()
                TcpReceiving.NotReceiving.Ended(endOf(installed.state))
            }
        }
    }

    private fun endOf(state: ReadState): End =
        when (state) {
            is ReadState.Failed ->
                (
                    try {
                        scopedReads.failure(state.cause)
                    } catch (_: Throwable) {
                        null
                    }
                ) as? End
                    ?: End.Threw(state.cause)
            else -> End.PeerFinished
        }

    /** A deadline abandons only the wait: what the loop reads meanwhile is the next read's. */
    private suspend fun awaitBytes(deadline: Duration): PlatformBuffer {
        try {
            return seat.read(deadline, endOfStream)
        } catch (expired: ReadDeadlineExpired) {
            throw TransportException(TransportFailure.Timeout.Read(deadline, expired.stall))
        }
    }

    private fun eof(): Throwable = endOfStream()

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

    /**
     * TLS's raw read when the seat can wait with no buffer: the room is asked for after the bytes arrive, so a parked read
     * holds nothing; then as [read], the rest of what the seat read staying the seat's.
     */
    override suspend fun readCiphertext(
        room: CiphertextRoom,
        timeout: Duration,
    ): Int =
        readMutex.withLock {
            offTheAndroidMainThread {
                val bytes = seat.reader.takeAheadOr { awaitBytes(timeout) }
                val into =
                    try {
                        room.room()
                    } catch (e: Throwable) {
                        // No room for them: the bytes stay the seat's (read again, or freed when it closes), never dropped.
                        seat.reader.unread(bytes)
                        throw e
                    }
                val n = bytes.moveInto(into)
                if (bytes.hasRemaining()) seat.reader.unread(bytes) else seat.chunks.giveBack(bytes)
                n
            }
        }

    final override fun staged(bytes: Int) = seat.writer.tally.copied(bytes.toLong())

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult =
        offTheAndroidMainThread {
            if (!isOpen) throw TransportException(ClosedFault.Closed)
            val tls = tlsHandler
            val jvm = buffer.unwrapFully()
            val taken =
                when {
                    jvm !is BaseJvmBuffer -> writeMessage(listOf(buffer), deadline)
                    tls != null -> tls.wrap(jvm, deadline).count
                    else -> rawSocketWrite(jvm, deadline)
                }
            WriteResult.Wrote.of(taken, buffer.remaining())
        }

    /** All of [buffers] as one message, whatever memory they are in: TLS seals them in one turn, and the seat's queue takes them together. */
    private suspend fun writeMessage(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Int {
        val tls = tlsHandler
        if (tls != null) {
            var sealed = 0
            tls.wrapAll(deadline) { seal -> for (buffer in buffers) sealed += writeAny(buffer, seal).count }
            return sealed
        }
        val direct = areDirect(buffers)
        val clock = config.clocks.monotonic
        val written =
            if (direct) {
                seat.writer.writeGroupWithin(unwrapped(buffers), deadline, clock)
            } else {
                val pieces = Staging(buffers.maxOf { it.remaining() })
                try {
                    val taken = buffers.map { it.unwrapFully() as? BaseJvmBuffer ?: it }
                    seat.writer.writeStagedWithin(taken, pieces, deadline, clock)
                } finally {
                    pieces.free()
                }
            }
        if (written < 0) {
            // Destructive when part of the write may be out (RFC_WRITE_TIMEOUT_CONTRACT §4): the write capacity is gone.
            // Nothing of it left (WRITE_EXPIRED_UNSENT): the link goes on.
            if (written == WRITE_EXPIRED) abort()
            throw TransportException(TransportFailure.Timeout.Write(deadline, seat.loop.stallNow()))
        }
        if (!direct) buffers.movedPastWritten()
        return written
    }

    /**
     * The buffers go in one gather: they enter the seat's write queue together and leave in one `writev` of the channel
     * (a short write resumes at the exact byte, across buffers). TLS wraps each buffer in turn, and a buffer the channel cannot
     * take as it is goes a copied piece at a time: one message all the same.
     */
    override suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten> {
        if (buffers.size < 2) return super.writeGathered(buffers, deadline)
        val written =
            offTheAndroidMainThread {
                if (!isOpen) throw TransportException(ClosedFault.Closed)
                if (tlsHandler != null) seat.writer.tally.split()
                writeMessage(buffers, deadline)
            }
        return Outcome.ok(BytesWritten(written))
    }

    /** Whether the channel takes all of [buffers] as they are: each has a JVM buffer under it. */
    private fun areDirect(buffers: List<ReadBuffer>): Boolean {
        for (i in 0 until buffers.size) if (buffers[i].unwrapFully() !is BaseJvmBuffer) return false
        return true
    }

    /** The JVM buffers under [buffers]; [buffers] itself when they already are. */
    private fun unwrapped(buffers: List<ReadBuffer>): List<ReadBuffer> {
        for (i in 0 until buffers.size) if (buffers[i].unwrapFully() !== buffers[i]) return buffers.map { it.unwrapFully() }
        return buffers
    }

    internal override suspend fun endPlainWrites() {
        if (tlsHandler == null && ::seat.isInitialized) seat.writer.endWrites()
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
            // Part of the write may be out: the link ends. Nothing of it left (it waited in the queue, or its gather withdrew it): it goes on.
            if (expired.bytesMayBeOut) abort()
            throw TransportException(TransportFailure.Timeout.Write(timeout, expired.stall))
        }
    }

    /** True once [resetNow] handed the channel to the seat's reset: a close after it must not end the channel with a FIN first. */
    @Volatile
    private var reset = false

    /** The seat's reads and writes are told why before the connection is aborted. */
    internal override fun cutLink() {
        if (::seat.isInitialized) seat.abort(TransportException(ClosedFault.WriteCancelledInFlight))
        super.cutLink()
    }

    override fun resetNow() {
        if (::seat.isInitialized) {
            reset = true
            seat.abort()
        }
    }

    /**
     * What the caller's close returns at once and the background finishes: the codec writes still owed, each within the
     * connection's own write policy, and then the goodbye (under TLS: close_notify after every byte written), within
     * [goodbyeLimit] counted from the moment the owed writes are gone; then the seat, then the channel.
     */
    override suspend fun close() {
        val limit = goodbyeLimit(writePolicy)
        // Codec writes still owed leave first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) {
            markClosing()
            if (tlsHandler == null || reset) {
                closeNow(limit)
            } else {
                // Runs in this turn until it must wait (a full send buffer, a write under way), and then on the IO threads: the close returns.
                // Nobody waits for it: what it throws is told to the observer as the link's end, never to the process's handler.
                CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        closeNow(limit)
                    } catch (e: Throwable) {
                        scopedReads.threw(e)
                    }
                }
            }
        }
    }

    /** How long a close may keep reading and dropping what the peer still sends: the goodbye's limit, set by the close. */
    @Volatile
    private var drainLimit: Duration = GOODBYE_LIMIT

    /**
     * The goodbye, then the channel: the seat ends our direction (the FIN) after everything written, reads and drops what still
     * arrives until the peer's end or [drainLimit], and only then closes the channel (see [TcpSeat.finish]). A close with bytes
     * the peer sent unread would otherwise reset the connection, and a reset lets the peer's stack throw away what it has not
     * read yet: our data and our close_notify. The loop does the draining; nothing waits and no thread is held.
     */
    private suspend fun closeNow(limit: Duration) {
        // The reset command owns the channel (it lingers zero, then closes): a graceful close here could win the race and send a FIN.
        if (reset) return
        drainLimit = limit
        try {
            // The limit is spent: what is part out is not waited for again, and a FIN would follow a part.
            sayGoodbye(limit, gaveUp = ::resetNow)
        } finally {
            // A caller already cancelled (a close in its finally) still closes the channel.
            withContext(NonCancellable) { offTheAndroidMainThread { super.close() } }
        }
    }

    /** The seat's own close, which seats the channel's last turn on its loop: the channel is closed there, within [drainLimit]. */
    internal override suspend fun closeChannel() {
        // The reset command owns the channel (see [closeNow]).
        if (reset) return
        if (::seat.isInitialized) {
            val clock = config.clocks.monotonic
            lateinit var timer: Job
            val ended = Runnable { timer.cancel() }
            // The limit counts from this close, read here: read in the coroutine it would be read whenever a worker got to it.
            val until = clock.now().after(drainLimit)
            timer =
                CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                    clock.sleepUntil(until)
                    seat.endDrain()
                }
            if (seat.finish(ended)) {
                timer.start()
                return
            }
            timer.cancel()
        }
        super.closeChannel()
        // This thread closed the channel, after the seat's close (or abort) asked the loop to cancel its key: tell the loop (see TcpSeat.channelClosed).
        if (::seat.isInitialized) seat.channelClosed()
    }
}

/** The read buffers of every seat on the default factory: what one connection's read gave back, the next one's takes. */
internal val sharedSeatReads: ReadBufferSource by lazy { ReadBufferSource(TcpConfig.Default) }

/**
 * The part of a TLS record that has not all arrived, shared by the process's connections: its smallest buffer is 4 KiB, so
 * the part of a record a connection waits with is about that part's size, not a read's (64 KiB).
 */
internal val sharedPartialRecords: ReadBufferSource by lazy {
    ReadBufferSource(TcpConfig.client(TransportConfig.Default.withIo(TransportConfig.Default.io.withReadBufferSize(4_096.bytes))))
}
