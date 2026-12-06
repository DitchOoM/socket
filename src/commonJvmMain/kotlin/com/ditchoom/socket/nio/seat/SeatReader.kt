@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.resumeOffThisThread
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * Who may read the channel, and what a read finds. The reader reads it itself while [Idle] (the loop never does), and
 * the loop reads it while a reader waits or after one gave up ([Waiting], [Abandoned]); so the channel always has one
 * reader, and bytes keep their order. Bytes the loop reads always wait in [Ahead] for a reader to take on its own
 * thread: a wake carries no bytes, so a reader cancelled after it was woken loses none.
 */
private sealed interface ReadState {
    /** Nobody waits and nothing is read ahead: the next read reads the channel on its own thread. */
    data object Idle : ReadState

    /**
     * A reader waits; the loop reads for it when the channel is readable, and wakes it. [due] names this wait to its
     * deadline: the deadline of an earlier wait that fires late finds another [due] and does nothing.
     */
    class Waiting(
        val reader: CancellableContinuation<Unit>,
        val due: Long,
    ) : ReadState

    /** The reader that waited gave up (a deadline or a cancellation): the loop still reads, and keeps the bytes for the next read. */
    data object Abandoned : ReadState

    /**
     * Bytes the loop read: the next read takes them. A seat has one, reused for every delivery (so the loop delivers
     * with nothing allocated): only the loop fills it, while the state is [Waiting] or [Abandoned], and the
     * compare-and-set that publishes it orders the fill before any read of it.
     */
    class Ahead : ReadState {
        lateinit var buffer: PlatformBuffer
    }

    /** The peer finished sending. */
    data object Finished : ReadState

    /** The channel failed or closed: every read from now fails with [cause]. */
    class Failed(
        val cause: Throwable,
    ) : ReadState
}

/**
 * A seat's read side. A read takes bytes read ahead, else reads the channel inline (no loop, no hand-off) and only
 * when nothing is there waits for the loop, which reads into a pooled buffer, parks it as read ahead and wakes the
 * reader to take it. One reader at a time (the socket's read mutex); the loop's side runs only on the loop.
 */
internal class SeatReader(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
    private val wake: Wake = Wake.OffThisThread,
    private val deadlines: ReadDeadlines = ReadDeadlines.None,
) {
    private val state = AtomicReference<ReadState>(ReadState.Idle)
    private val ahead = ReadState.Ahead()

    /** The latest deadline that expired a wait, by the due it named; only the loop writes it. */
    @Volatile
    private var expiry: Expiry = Expiry.NotExpired

    /**
     * Bytes, never empty. Throws [eof] at the end of the stream and the failure once the channel failed. A caller
     * already cancelled takes nothing: what was read ahead stays for the next read.
     */
    suspend fun read(
        timeout: Duration = Duration.INFINITE,
        eof: () -> Throwable,
    ): PlatformBuffer {
        currentCoroutineContext().ensureActive()
        while (true) {
            when (val now = state.get()) {
                is ReadState.Ahead -> {
                    val bytes = now.buffer
                    if (state.compareAndSet(now, ReadState.Idle)) return bytes
                }
                ReadState.Idle -> return readInline(timeout) ?: continue
                ReadState.Abandoned -> awaitLoop(timeout)
                ReadState.Finished -> throw eof()
                is ReadState.Failed -> throw now.cause
                // Only one reader at a time: a second one is a caller bug, refused before any byte moves.
                is ReadState.Waiting -> throw ConcurrentRead()
            }
        }
    }

    /** Bytes read now, or null once the state moved (the stream ended, or the reader waited): the caller looks again. */
    private suspend fun readInline(timeout: Duration): PlatformBuffer? {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(byteBufferOf(buffer))
            } catch (e: IOException) {
                buffer.freeNativeMemory()
                end(ReadState.Failed(wrapJvmException(e)))
                return null
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffer.freeNativeMemory()
        if (n < 0) end(ReadState.Finished) else awaitLoop(timeout)
        return null
    }

    /**
     * Waits until the loop moved the state on (bytes read ahead, the end, a failure); the caller then looks again. The
     * state is read and claimed in one place, because the loop may move it between the caller's look and this wait.
     * A reader gives up here, on its own thread, never in a cancellation handler: the loop's wake then allocates
     * nothing, and bytes delivered meanwhile stay read ahead.
     *
     * A finite [timeout] arms the seat's one read deadline only once the reader waits, and disarms it when the wait ends;
     * a read that finds bytes allocates and arms nothing. The deadline passing wakes the reader with
     * [ReadDeadlineExpired], and the loop keeps reading for the abandoned read, as for a cancelled one.
     */
    internal suspend fun awaitLoop(timeout: Duration = Duration.INFINITE) {
        val finite = timeout.isFinite()
        // Named before the wait, not by it: the deadline of this wait is the only one that may end it.
        val due = if (finite) deadlines.dueIn(timeout) else 0L
        try {
            suspendCancellableCoroutine<Unit> { cont -> park(cont, due, finite) }
        } catch (cancelled: CancellationException) {
            // Only this caller waits (the read mutex), so a cancelled waiter still waiting is this one.
            val now = state.get()
            if (now is ReadState.Waiting && now.reader.isCancelled) state.compareAndSet(now, ReadState.Abandoned)
            throw cancelled
        } finally {
            if (finite) deadlines.disarm()
        }
        // Written by the loop before it woke this reader, so the wake orders it before this look.
        val said = expiry
        if (finite && said is Expiry.Fired && said.due == due) throw ReadDeadlineExpired(due, said.stall)
    }

    private fun park(
        cont: CancellableContinuation<Unit>,
        due: Long,
        finite: Boolean,
    ) {
        val waiting = ReadState.Waiting(cont, due)
        while (true) {
            when (val now = state.get()) {
                // Idle arms read interest; Abandoned has it armed still.
                ReadState.Idle, ReadState.Abandoned ->
                    if (state.compareAndSet(now, waiting)) {
                        if (now === ReadState.Idle) loopSide.armRead()
                        // Armed only once the wait is published: a deadline that fires finds it.
                        if (finite) deadlines.arm(due)
                        return
                    }
                // Moved since the caller looked (bytes read ahead, the end, a failure, a second reader): look again.
                is ReadState.Ahead, ReadState.Finished, is ReadState.Failed, is ReadState.Waiting -> {
                    cont.resumeWith(Result.success(Unit))
                    return
                }
            }
        }
    }

    /**
     * Loop thread: the read deadline named [due] fired, with [stall] what the loop showed. A wait still waiting under that
     * name is abandoned and its reader woken to learn it; a wait the loop delivered to, or that another deadline names,
     * is left alone.
     */
    fun expire(
        due: Long,
        stall: LocalStall,
    ) {
        val now = state.get()
        if (now is ReadState.Waiting && now.due == due && state.compareAndSet(now, ReadState.Abandoned)) {
            expiry = Expiry.Fired(due, stall)
            wake.wake(now.reader)
        }
    }

    /** Loop thread: the channel is readable. Returns whether read interest stays on (someone still wants bytes). */
    fun readable(): Boolean {
        when (state.get()) {
            is ReadState.Waiting, ReadState.Abandoned -> Unit
            // Stale readiness: nobody asked, so the loop leaves the channel to the reader.
            else -> return false
        }
        val buffer = buffers.take()
        val n =
            try {
                channel.read(byteBufferOf(buffer))
            } catch (e: IOException) {
                buffer.freeNativeMemory()
                end(ReadState.Failed(wrapJvmException(e)))
                return false
            }
        if (n == 0) {
            buffer.freeNativeMemory()
            return true
        }
        if (n < 0) {
            buffer.freeNativeMemory()
            end(ReadState.Finished)
            return false
        }
        buffer.resetForRead()
        deliver(buffer)
        return false
    }

    /** Loop thread: parks [buffer] read ahead and wakes a waiting reader, which takes it itself. */
    private fun deliver(buffer: PlatformBuffer) {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Waiting, ReadState.Abandoned -> {
                    ahead.buffer = buffer
                    if (state.compareAndSet(now, ahead)) {
                        if (now is ReadState.Waiting) wake.wake(now.reader)
                        return
                    }
                }
                // Closed meanwhile: nobody will take these bytes.
                ReadState.Finished, is ReadState.Failed -> {
                    buffer.freeNativeMemory()
                    return
                }
                // Only a reader leaves Ahead for Idle, and the loop reads only while one is owed bytes: never these.
                ReadState.Idle, is ReadState.Ahead -> throw ReadOutOfTurn()
            }
        }
    }

    /** Any thread: the stream ended or failed. A waiting reader is woken to learn it; bytes read ahead are freed. */
    private fun end(end: ReadState) {
        while (true) {
            val now = state.get()
            when (now) {
                ReadState.Finished, is ReadState.Failed -> return
                else -> if (!state.compareAndSet(now, end)) continue
            }
            when (now) {
                is ReadState.Waiting -> wake.wake(now.reader)
                is ReadState.Ahead -> now.buffer.freeNativeMemory()
                else -> Unit
            }
            return
        }
    }

    /** Any thread: the channel failed or closed with [cause]. */
    fun fail(cause: Throwable) = end(ReadState.Failed(cause))

    private fun byteBufferOf(buffer: PlatformBuffer) = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer
}

/** Whether a wait's deadline passed, and what the loop showed then. */
internal sealed interface Expiry {
    data object NotExpired : Expiry

    class Fired(
        val due: Long,
        val stall: LocalStall,
    ) : Expiry
}

/** The read's deadline passed while it waited for the loop; [stall] is what the loop showed as it fired. */
internal class ReadDeadlineExpired(
    val due: Long,
    val stall: LocalStall,
) : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** The seat's one read deadline: made once, armed only while a read waits. */
internal interface ReadDeadlines {
    /** The time a wait that begins now and lasts [timeout] is due, strictly later than the last one named. */
    fun dueIn(timeout: Duration): Long

    /** Arms the deadline for [due]; called once the wait is published. */
    fun arm(due: Long)

    /** The wait ended, whichever way. */
    fun disarm()

    object None : ReadDeadlines {
        override fun dueIn(timeout: Duration): Long = error("no deadline")

        override fun arm(due: Long) = error("no deadline")

        override fun disarm() = error("no deadline")
    }
}

/** A non-blocking read of the seat's channel: bytes read, 0 when none are there, -1 at the end of the stream. */
internal fun interface ChannelRead {
    @Throws(IOException::class)
    fun read(into: ByteBuffer): Int
}

/** Where a seat's reads get their buffers: pooled, sized once for the connection. */
internal fun interface ChunkSource {
    fun take(): PlatformBuffer
}

/** The seat's side of read interest: turns it on, on the loop. */
internal fun interface ReadInterest {
    fun armRead()
}

/** How the loop (or a close) wakes a waiting reader: [OffThisThread] everywhere but in a model checker. */
internal fun interface Wake {
    fun wake(reader: CancellableContinuation<Unit>)

    /** The reader's code never runs on the waking thread (the loop's, or a closer's). */
    object OffThisThread : Wake {
        override fun wake(reader: CancellableContinuation<Unit>) = reader.resumeOffThisThread(Result.success(Unit))
    }
}

/** A second read started while one waited: reads are one at a time. */
internal class ConcurrentRead : IllegalStateException("a read is already waiting on this socket")

/** The loop found the read state where only a reader puts it: the seat's hand-off is broken. */
internal class ReadOutOfTurn : IllegalStateException("the loop delivered bytes while no read was owed them")
