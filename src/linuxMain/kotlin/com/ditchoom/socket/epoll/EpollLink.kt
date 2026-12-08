@file:OptIn(InternalSocketLoopApi::class, InternalSocketApi::class, ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.DirectReadFairness
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.OpenSslClient
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketDescriptor
import com.ditchoom.socket.SocketIOException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TlsWaited
import com.ditchoom.socket.TlsWant
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.WithinDeadline
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.Ops
import com.ditchoom.socket.loop.Readiness
import com.ditchoom.socket.loop.edge.ReadinessSeat
import com.ditchoom.socket.nio.seat.ReadDeadlineExpired
import com.ditchoom.socket.nio.seat.TcpSeat
import com.ditchoom.socket.nio.seat.Whose
import com.ditchoom.socket.nio.seat.WriteDeadlineExpired
import com.ditchoom.socket.nio.seat.writeWithin
import com.ditchoom.socket.throwSocketException
import com.ditchoom.socket.withinDeadline
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import platform.posix.SHUT_WR
import platform.posix.shutdown
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A connected socket on an owned loop: plain TCP on a [TcpSeat], or TLS over the same descriptor. */
internal sealed class EpollLink(
    val channel: EpollChannel,
) {
    /** Bytes, never empty, within [deadline]; [SocketClosedException.EndOfStream] at the peer's end. */
    abstract suspend fun read(deadline: Duration): ReadBuffer

    /** Bytes there now, as [com.ditchoom.socket.io.ChunkReads.now] answers them. */
    open fun readNow(): Any = NotNow

    /** Bytes to lend, as [read]; they come back with [giveBack]. */
    open suspend fun readLent(deadline: Duration): ReadBuffer = read(deadline)

    open fun giveBack(bytes: PlatformBuffer) = bytes.freeNativeMemory()

    /** Writes [buffer], or some of it, and moves its position past what was written: how many. */
    abstract suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): Int

    open fun writeNow(buffer: ReadBuffer): Any = NotNow

    /** Our end, after every byte written; reads go on. */
    abstract suspend fun shutdownWrite()

    /** Any thread, any number of times: everything waiting fails, and the descriptor goes with the last one using it. */
    abstract fun close()

    protected fun sendFin() = channel.use { fd -> if (shutdown(fd, SHUT_WR) != 0) throwSocketException("shutdown") }
}

/** Plain TCP: the seat reads and writes on the caller's thread while the socket can, and waits on its loop when it cannot. */
internal class PlainLink(
    channel: EpollChannel,
    private val seat: TcpSeat,
) : EpollLink(channel) {
    private val readMutex = Mutex()
    private val fairness = DirectReadFairness()

    /** The reader's, under its mutex: whether a read that could not wait put off the yield it was due. */
    private var turn = Turn.Kept

    private enum class Turn { Kept, Owed }

    private val endOfStream: () -> Throwable = { SocketClosedException.EndOfStream() }

    override suspend fun read(deadline: Duration): ReadBuffer =
        readMutex.withLock {
            seat.chunks.readFor(Whose.Callers)
            seat.chunks.owned(awaitBytes(deadline))
        }

    override suspend fun readLent(deadline: Duration): ReadBuffer =
        readMutex.withLock {
            seat.chunks.readFor(Whose.Librarys)
            awaitBytes(deadline)
        }

    /** A deadline abandons only the wait: what the loop reads meanwhile is the next read's. */
    private suspend fun awaitBytes(deadline: Duration): PlatformBuffer {
        if (turn == Turn.Owed || fairness.yieldDue()) {
            turn = Turn.Kept
            yield()
        }
        try {
            return seat.read(deadline, endOfStream)
        } catch (expired: ReadDeadlineExpired) {
            throw SocketTimeoutException(TimeoutContext.Read(deadline), expired.stall)
        } catch (broken: SocketClosedException) {
            // The peer's end ends reads only; anything else ended the connection.
            if (broken !is SocketClosedException.EndOfStream) close()
            throw broken
        }
    }

    override fun readNow(): Any {
        if (!readMutex.tryLock()) return NotNow
        try {
            if (fairness.yieldDue()) turn = Turn.Owed
            if (turn == Turn.Owed) return NotNow
            seat.chunks.readFor(Whose.Librarys)
            return seat.reader.readNow(endOfStream)
        } finally {
            readMutex.unlock()
        }
    }

    override fun giveBack(bytes: PlatformBuffer) = seat.chunks.giveBack(bytes)

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): Int =
        try {
            if (deadline.isInfinite()) seat.writer.write(buffer) else seat.writeWithin(buffer, deadline)
        } catch (expired: WriteDeadlineExpired) {
            // Destructive like every bounded write here (RFC_WRITE_TIMEOUT_CONTRACT §4): the write capacity is gone.
            close()
            throw SocketTimeoutException(TimeoutContext.Write(deadline), expired.stall)
        } catch (broken: SocketClosedException) {
            close()
            throw broken
        }

    override fun writeNow(buffer: ReadBuffer): Any = seat.writer.writeNow(buffer)

    override suspend fun shutdownWrite() = sendFin()

    override fun close() {
        // The seat first, so a waiting read fails with the close's cause, not the closed descriptor's.
        seat.close()
        channel.closeNow()
    }
}

/** TLS: OpenSSL reads and writes the descriptor on the caller's thread, and waits on the loop for it to be ready. */
internal class TlsLink(
    channel: EpollChannel,
    loop: ChannelLoop,
    tls: TlsConfig,
    private val config: TransportConfig,
) : EpollLink(channel) {
    private val seat = ReadinessSeat(channel.socket, Ops.READ, loop) { channel.closeNow() }

    /** A side of the seat takes one waiter at a time, and a read may have to wait until the socket takes a write. */
    private val sides = TlsWant.entries.map { Mutex() }

    private val client = OpenSslClient(tls, ::await)

    init {
        channel.teardown = client::free
    }

    suspend fun handshake(
        host: String,
        timeout: Duration,
    ) = held { fd -> client.handshake(fd, host, timeout) }

    /** The descriptor, and with it OpenSSL's state, is held across the whole call, its waits included. */
    private suspend inline fun <T> held(block: (fd: Int) -> T): T = channel.use(block)

    private suspend fun await(
        @Suppress("UNUSED_PARAMETER") lane: SocketDescriptor.Lane,
        want: TlsWant,
        within: Duration,
    ): TlsWaited {
        val waited =
            if (within.isInfinite()) WithinDeadline.Completed(ready(want)) else withinDeadline(within) { ready(want) }
        return when (waited) {
            WithinDeadline.Expired -> TlsWaited.TimedOut
            is WithinDeadline.Completed ->
                when (waited.value) {
                    Readiness.Ready -> TlsWaited.Ready
                    Readiness.Closed -> throw SocketClosedException.General("Socket is closed")
                }
        }
    }

    private suspend fun ready(want: TlsWant): Readiness =
        sides[want.ordinal].withLock {
            when (want) {
                TlsWant.Readable -> seat.awaitIncoming()
                TlsWant.Writable -> seat.awaitWritable()
            }
        }

    override suspend fun read(deadline: Duration): ReadBuffer =
        held {
            val buffer = config.bufferFactory.allocate(config.io.readBufferSize)
            val got =
                try {
                    readInto(buffer, deadline)
                } catch (e: Throwable) {
                    // OpenSSL wrote nothing to it: a call that decrypted bytes returned them.
                    buffer.freeNativeMemory()
                    throw e
                }
            if (got == 0) {
                buffer.freeNativeMemory()
                throw SocketClosedException.EndOfStream()
            }
            buffer.position(got)
            buffer.resetForRead()
            buffer
        }

    private suspend fun readInto(
        buffer: PlatformBuffer,
        deadline: Duration,
    ): Int {
        val native = buffer.nativeMemoryAccess
        val managed = buffer.managedMemoryAccess
        return when {
            native != null -> client.read(native.nativeAddress.toCPointer()!!, buffer.capacity, deadline)
            managed != null ->
                managed.backingArray.usePinned { client.read(it.addressOf(managed.arrayOffset), buffer.capacity, deadline) }
            else -> throw SocketIOException("The read buffer has no memory the kernel can write to")
        }
    }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): Int = held { client.write(buffer, deadline) }

    override suspend fun shutdownWrite() =
        held {
            client.sendCloseNotify()
            sendFin()
        }

    private enum class Life { Open, Closed }

    private val life = AtomicReference(Life.Open)

    override fun close() {
        // The seat's close is called once: its task is queued at most once.
        if (life.exchange(Life.Closed) == Life.Open) seat.close()
        channel.closeNow()
    }
}
