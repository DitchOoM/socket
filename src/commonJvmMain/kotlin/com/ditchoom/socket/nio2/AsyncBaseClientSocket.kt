@file:OptIn(com.ditchoom.socket.loop.InternalSocketLoopApi::class)

package com.ditchoom.socket.nio2

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.data.freeIfData
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.ScopedSends
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.WithinDeadline
import com.ditchoom.socket.io.OrderedWrites
import com.ditchoom.socket.io.OwnedChunks
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.loop.resumeOffThisThread
import com.ditchoom.socket.nio.ByteBufferClientSocket
import com.ditchoom.socket.nio.ReadCarry
import com.ditchoom.socket.nio2.util.assignedPort
import com.ditchoom.socket.offTheAndroidMainThread
import com.ditchoom.socket.translateRead
import com.ditchoom.socket.withinDeadline
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.CompletionHandler
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

@OptIn(InternalSocketApi::class)
abstract class AsyncBaseClientSocket(
    config: TransportConfig = TransportConfig(),
) : ByteBufferClientSocket<AsynchronousSocketChannel>(config) {
    private val readMutex = Mutex()

    override fun toString() = "${super.toString()} orphanedReadPending=${inFlightRead != null}"

    /**
     * The single outstanding read, if one is in flight — enforces single-flight (§3.2), and is the
     * *orphaned* read (RFC §3.2): the JDK's timed `AsynchronousSocketChannel.read` is destructive — an
     * elapsed timeout arms `readKilled` and kills the read half. To enforce a deadline **non-destructively**
     * the read is started with **no** JDK timeout ([Duration.INFINITE] semantics: the untimed overload) and
     * is completed straight from the JDK's completion handler, while the caller
     * `withTimeout`s only the *wait*. On timeout the wait is abandoned; the read (and the receive buffer it
     * owns) survives to be re-awaited by the next `read()`. Closing the channel completes it exceptionally.
     */
    private var inFlightRead: InFlightRead? = null

    /** Reads started on the channel, plain and TLS's raw ones; written under [readMutex], read by tests. */
    internal var socketReadsStarted = 0L
        private set

    /**
     * An orphaned read: the pooled [buffer] a read started on the channel fills, and where that read's outcome
     * waits for whoever awaits it. The buffer's lifetime **follows the read, not the caller** — it is freed only
     * once the read completes (fails / EOF), never on a caller timeout, so a caller that gave up waiting can't
     * free a buffer a live read is still writing into (the QUIC-JNI UAF class, §3.2).
     *
     * This is the JDK's completion handler itself, and it never resumes a continuation inline: the JDK runs it on
     * its own pool thread, which must not run a caller's code, so [resumeOffThisThread] resumes the awaiter
     * through its own dispatcher (one hand-off, the awaiter's) and moves one with no real dispatcher to
     * `Dispatchers.Default`.
     */
    private class InFlightRead(
        val buffer: PlatformBuffer,
    ) : CompletionHandler<Int, Unit> {
        private sealed interface State {
            /** The read is outstanding and nobody waits for it. */
            data object Pending : State

            class Waiting(
                val continuation: CancellableContinuation<Int>,
            ) : State

            class Done(
                val outcome: Result<Int>,
            ) : State
        }

        private val state = AtomicReference<State>(State.Pending)

        override fun completed(
            result: Int,
            attachment: Unit,
        ) = finish(Result.success(result))

        override fun failed(
            exc: Throwable,
            attachment: Unit,
        ) = finish(Result.failure(wrapJvmException(exc)))

        private fun finish(outcome: Result<Int>) {
            val done = State.Done(outcome)
            while (true) {
                when (val current = state.get()) {
                    State.Pending -> if (state.compareAndSet(current, done)) return
                    is State.Waiting ->
                        if (state.compareAndSet(current, done)) {
                            current.continuation.resumeOffThisThread(outcome)
                            return
                        }
                    is State.Done -> return
                }
            }
        }

        /** The bytes read (negative at end of stream), or the failure. Cancelling the wait leaves the read outstanding. */
        suspend fun await(): Int =
            suspendCancellableCoroutine { continuation ->
                while (true) {
                    when (val current = state.get()) {
                        State.Pending -> {
                            val waiting = State.Waiting(continuation)
                            if (state.compareAndSet(current, waiting)) {
                                continuation.invokeOnCancellation { state.compareAndSet(waiting, State.Pending) }
                                return@suspendCancellableCoroutine
                            }
                        }
                        // Already finished: this is the caller's own thread, so resuming here runs nothing foreign.
                        is State.Done -> {
                            continuation.resumeWith(current.outcome)
                            return@suspendCancellableCoroutine
                        }
                        // The read mutex admits one awaiter at a time; were another to arrive, it takes over the wait.
                        is State.Waiting -> {
                            val takeover = State.Waiting(continuation)
                            if (state.compareAndSet(current, takeover)) {
                                continuation.invokeOnCancellation { state.compareAndSet(takeover, State.Pending) }
                                current.continuation.cancel()
                                return@suspendCancellableCoroutine
                            }
                        }
                    }
                }
            }
    }

    override suspend fun remotePort() = socket.assignedPort(remote = true)

    @InternalSocketApi
    override val scopedReads = ScopedReads(OwnedChunks(::readOwned))

    @InternalSocketApi
    override val scopedSends = ScopedSends(OrderedWrites(::write), scopedReads)

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun read(deadline: Duration): ReadResult = scopedReads.owned { readOwned(deadline) }

    private suspend fun readOwned(deadline: Duration): ReadResult =
        offTheAndroidMainThread(onAbandoned = { it.freeIfData() }) { translateRead { readRaw(deadline) } }

    private suspend fun readRaw(deadline: Duration): ReadBuffer {
        if (!isOpen) throw SocketClosedException.General("Socket is closed.")
        tlsHandler?.let { return it.unwrap(deadline) }
        // The JDK's timed read is destructive (`readKilled`), so route the plain read through the
        // orphaned-read single-flight (RFC §3.2) instead — enforced *and* non-destructive.
        return orphanedReadRaw(deadline)
    }

    /**
     * The non-destructive read (RFC §3.2 orphaned-read single-flight). Enforces [deadline] by racing a
     * `withTimeout` against a read that owns its receive buffer and carries **no** JDK
     * timeout (so `readKilled` is never armed):
     *
     *  - **Enforced (Axis 1):** the caller waits at most [deadline] for the background read; on expiry
     *    it throws [SocketTimeoutException] rather than blocking forever.
     *  - **Non-destructive (Axis 2):** the timeout abandons only the *wait*. The background read keeps
     *    still pending in the channel with its buffer intact, left in [inFlightRead] for the next
     *    `read()` to re-await — so no bytes are lost and the connection stays usable.
     *  - **Buffer safety (§3.2):** the pooled buffer is freed only when the read itself completes
     *    (fails / EOF), never on a caller timeout, so a gave-up caller can't free a buffer a live read
     *    is still writing into.
     *
     * `withLock` serializes readers, so at most one background read is ever in flight.
     */
    private suspend fun orphanedReadRaw(deadline: Duration): ReadBuffer = readMutex.withLock { awaitOrphanedRead(deadline) }

    /** [orphanedReadRaw]'s read, under [readMutex]: the bytes the outstanding read took, in a pooled chunk. */
    private suspend fun awaitOrphanedRead(deadline: Duration): PlatformBuffer {
        val inFlight = inFlightRead ?: startOrphanedRead().also { inFlightRead = it }
        val waited =
            try {
                if (deadline.isInfinite()) {
                    WithinDeadline.Completed(inFlight.await())
                } else {
                    withinDeadline(deadline) { inFlight.await() }
                }
            } catch (e: CancellationException) {
                // The waiter was cancelled from outside; the read still owns the buffer, so leave it
                // orphaned for the next read() and let the cancellation propagate. (A close() is not a
                // cancellation here: it fails the read itself, below.)
                throw e
            } catch (e: Throwable) {
                // The read itself failed (deferred completed exceptionally) — it no longer touches
                // the buffer, so it's safe to release it and drop single-flight state.
                inFlightRead = null
                inFlight.buffer.freeNativeMemory()
                throw e
            }
        val bytesRead =
            when (waited) {
                is WithinDeadline.Completed -> waited.value
                // Our deadline elapsed: orphan the read (keep the buffer + single-flight state) and
                // abandon only the wait. The next read() re-awaits this same background read.
                WithinDeadline.Expired -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
            }
        inFlightRead = null
        if (bytesRead < 0) {
            inFlight.buffer.freeNativeMemory()
            throw endOfStream("Received $bytesRead from server indicating a socket close.")
        }
        inFlight.buffer.resetForRead()
        return inFlight.buffer
    }

    /**
     * Starts the read that backs [orphanedReadRaw]. It runs with the untimed overload, i.e. a
     * [Duration.INFINITE] deadline on purpose: enforcement is the caller's `withTimeout`, never the
     * JDK's destructive timeout — the read must genuinely stay outstanding so it survives a caller
     * timeout (RFC §3.2).
     */
    private fun startOrphanedRead(): InFlightRead {
        socketReadsStarted++
        val buffer = readBufferSource.acquire(readChunk)
        // Started right here and completed by the JDK's completion handler: no coroutine is launched for the
        // read, so there is no dispatch to start it and none to resume it.
        val read = InFlightRead(buffer)
        try {
            socket.read((buffer.unwrapFully() as BaseJvmBuffer).byteBuffer, Unit, read)
        } catch (e: Throwable) {
            // Nothing is reading into it: the buffer goes back, whatever the throw was.
            buffer.freeNativeMemory()
            throw if (e is IOException) wrapJvmException(e) else e
        }
        return read
    }

    /** Bytes an orphaned read took that TLS's raw read has not copied out yet: freed by [close]. */
    private val carry = ReadCarry()

    /**
     * TLS's raw read: a chunk read as a plain read is ([orphanedReadRaw]: [readChunk] bytes, several records), copied
     * into [buffer], the rest kept for the next. A deadline abandons only the wait, as a plain read's does.
     */
    override suspend fun read(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int = readMutex.withLock { offTheAndroidMainThread { carry.copyInto(buffer) { awaitOrphanedRead(timeout) } } }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten =
        offTheAndroidMainThread {
            if (!isOpen) throw SocketClosedException.General("Socket is closed.")
            writeAny(buffer) { jvm ->
                tlsHandler?.wrap(jvm, deadline) ?: BytesWritten(rawSocketWrite(jvm, deadline))
            }
        }

    /**
     * Every write on this channel, plain or TLS records: one goes out at once when the channel is free, and writes
     * that arrive while one is in flight leave together in one gathering write (opportunistic packing). Built on the
     * first write, once the channel exists.
     */
    private val packer: Lazy<PackingWriter> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sink = Nio2GatherSink(socket)
            PackingWriter(sink) { cont, result -> cont.resumeOffThisThread(result) }.also { sink.writer = it }
        }

    internal override suspend fun rawSocketWrite(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        if (timeout.isInfinite()) return packer.value.write(buffer)
        // An opt-in Bounded(d) write that blows its deadline is DESTRUCTIVE (RFC_WRITE_TIMEOUT_CONTRACT §4): a write
        // still queued is dropped untouched, one in flight closes the channel; either way the connection's write
        // capacity is gone, so close, then surface the uniform typed Write timeout. UntilClosed never arms one.
        return when (val waited = withinDeadline(timeout) { packer.value.write(buffer) }) {
            is WithinDeadline.Completed -> waited.value
            WithinDeadline.Expired -> {
                close()
                throw SocketTimeoutException(TimeoutContext.Write(timeout), LocalStall.Unsupported)
            }
        }
    }

    override suspend fun close() {
        // Closing the channel (in super.close) is what completes the outstanding JDK read, exceptionally,
        // so no read leaks past close, and the gather in flight; writes still queued fail here.
        offTheAndroidMainThread { super.close() }
        carry.close()
        if (packer.isInitialized()) packer.value.close(SocketClosedException.General("Socket is closed."))
    }
}
