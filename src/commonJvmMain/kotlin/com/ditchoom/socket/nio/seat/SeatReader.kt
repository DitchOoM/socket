package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.nio.jvmBytes
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * A seat's read side. A read takes bytes read ahead, else reads the channel inline (no loop, no hand-off) and only
 * when nothing is there waits for the loop, which reads into a pooled buffer, parks it as read ahead and wakes the
 * reader to take it. One reader at a time (the socket's read mutex); the loop's side runs only on the loop.
 *
 * Read interest stays on after a delivery, so the next wait (a request's reply, say) costs no hop to the loop; the
 * loop drops it only when the channel turns readable with nobody owed the bytes, and the state records that
 * ([ReadState.Idle.Unarmed]), so the next wait asks for it again.
 */
internal class SeatReader(
    private val channel: ChannelRead,
    private val buffers: ChunkSource,
    private val loopSide: ReadInterest,
    private val wake: Wake = Wake.OffThisThread,
    private val deadlines: ReadDeadlines = ReadDeadlines.None,
) {
    private val state = AtomicReference<ReadState>(ReadState.Idle.Unarmed)
    private val slot = ReadState.Slot()
    private val aheadArmed = ReadState.Ahead(ReadState.Idle.Armed, slot)
    private val aheadUnarmed = ReadState.Ahead(ReadState.Idle.Unarmed, slot)

    /** The latest deadline that expired a wait, by the due it named; only the loop writes it. */
    @Volatile
    private var expiry: Expiry = Expiry.NotExpired

    /**
     * The read's limit and the due its wait is named by, set by [read] before it looks and read back where it waits.
     * They are fields, not parameters, so the read, the inline read and the wait carry no extra state across their
     * suspension: a read with no deadline allocates exactly what it did before deadlines. One reader at a time.
     */
    private var limit: Duration = Duration.INFINITE
    private var waitDue = 0L

    /** Whether a [readNow] just found the channel empty: the read after it waits at once, and does not ask the channel again. */
    private var looked = Looked.NotYet

    /** [read] within [timeout]: a wait that outlasts it throws [ReadDeadlineExpired]. */
    suspend fun read(
        timeout: Duration,
        eof: () -> Throwable,
    ): PlatformBuffer {
        limit = timeout
        return readLoop(eof)
    }

    suspend fun read(eof: () -> Throwable): PlatformBuffer = read(Duration.INFINITE, eof)

    /** Reader only: the bytes already read ahead, taken with no suspension (so no frame), else what [read] gives. */
    inline fun takeAheadOr(read: () -> PlatformBuffer): PlatformBuffer {
        while (true) {
            val now = state.get() as? ReadState.Ahead ?: return read()
            val bytes = slot.buffer
            if (state.compareAndSet(now, now.then)) return bytes
        }
    }

    /**
     * Bytes, never empty. Throws [eof] at the end of the stream and the failure once the channel failed. A caller
     * already cancelled takes nothing: what was read ahead stays for the next read.
     */
    private suspend fun readLoop(eof: () -> Throwable): PlatformBuffer {
        currentCoroutineContext().ensureActive()
        if (looked == Looked.FoundNothing) {
            looked = Looked.NotYet
            awaitLoop()
        }
        while (true) {
            when (val now = state.get()) {
                is ReadState.Ahead -> {
                    val bytes = slot.buffer
                    if (state.compareAndSet(now, now.then)) return bytes
                }
                is ReadState.Idle -> return readInline() ?: continue
                ReadState.Abandoned -> awaitLoop()
                ReadState.Finished -> throw eof()
                is ReadState.Failed -> throw now.cause
                // Only one reader at a time: a second one is a caller bug, refused before any byte moves.
                is ReadState.Waiting -> throw ConcurrentRead()
            }
        }
    }

    /** Reader only: the bytes there now; [NotNow] when a [read] must wait for them; or the failure, or [eof], it would throw. */
    fun readNow(eof: () -> Throwable): Any {
        looked = Looked.NotYet
        while (true) {
            when (val now = state.get()) {
                is ReadState.Ahead -> {
                    val bytes = slot.buffer
                    if (state.compareAndSet(now, now.then)) return bytes
                }
                is ReadState.Idle -> {
                    val got = readChannel()
                    if (got !== Moved) return got
                }
                ReadState.Abandoned -> return NotNow
                ReadState.Finished -> return eof()
                is ReadState.Failed -> return now.cause
                is ReadState.Waiting -> return ConcurrentRead()
            }
        }
    }

    /** One look at the channel: its bytes, [NotNow] when it had none, or [Moved] once its end moved the state. */
    private fun readChannel(): Any {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(buffer.jvmBytes)
            } catch (e: IOException) {
                buffers.giveBack(buffer)
                end(ReadState.Failed(wrapJvmException(e)))
                return Moved
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffers.giveBack(buffer)
        if (n < 0) {
            end(ReadState.Finished)
            return Moved
        }
        looked = Looked.FoundNothing
        return NotNow
    }

    /** Bytes read now, or null once the state moved (the stream ended, or the reader waited): the caller looks again. */
    private suspend fun readInline(): PlatformBuffer? {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(buffer.jvmBytes)
            } catch (e: IOException) {
                buffers.giveBack(buffer)
                end(ReadState.Failed(wrapJvmException(e)))
                return null
            }
        if (n > 0) {
            buffer.resetForRead()
            return buffer
        }
        buffers.giveBack(buffer)
        if (n < 0) end(ReadState.Finished) else awaitLoop()
        return null
    }

    /**
     * Waits until the loop moved the state on (bytes read ahead, the end, a failure); the caller then looks again. The
     * state is read and claimed in one place, because the loop may move it between the caller's look and this wait.
     * A reader gives up here, on its own thread, never in a cancellation handler: the loop's wake then allocates
     * nothing, and bytes delivered meanwhile stay read ahead.
     *
     * A finite [limit] arms the seat's one read deadline only once the reader waits, and disarms it when the wait ends;
     * a read that finds bytes arms nothing. The deadline passing wakes the reader with [ReadDeadlineExpired], and the
     * loop keeps reading for the abandoned read, as for a cancelled one.
     */
    internal suspend fun awaitLoop() {
        if (limit.isFinite()) waitDue = deadlines.dueIn(limit)
        try {
            suspendCancellableCoroutine<Unit> { cont -> park(cont) }
        } catch (cancelled: CancellationException) {
            // Only this caller waits (the read mutex), so a cancelled waiter still waiting is this one.
            val now = state.get()
            if (now is ReadState.Waiting && now.reader.isCancelled) state.compareAndSet(now, ReadState.Abandoned)
            throw cancelled
        } finally {
            if (limit.isFinite()) deadlines.disarm()
        }
        // Written by the loop before it woke this reader, so the wake orders it before this look.
        val said = expiry
        if (said is Expiry.Fired && said.due == waitDue && limit.isFinite()) throw ReadDeadlineExpired(waitDue, said.stall)
    }

    private fun park(cont: CancellableContinuation<Unit>) {
        val finite = limit.isFinite()
        val waiting = if (finite) ReadState.Timed(cont, waitDue) else ReadState.Waiting(cont)
        while (true) {
            when (val now = state.get()) {
                // Only Unarmed asks for read interest; Armed and Abandoned have it on still.
                is ReadState.Idle, ReadState.Abandoned ->
                    if (state.compareAndSet(now, waiting)) {
                        if (now === ReadState.Idle.Unarmed) loopSide.armRead()
                        // Armed only once the wait is published: a deadline that fires finds it.
                        if (finite) deadlines.arm(waitDue)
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
        if (now is ReadState.Timed && now.due == due && state.compareAndSet(now, ReadState.Abandoned)) {
            expiry = Expiry.Fired(due, stall)
            wake.wake(now.reader)
        }
    }

    /**
     * Loop thread: the channel is readable. Returns whether read interest stays on: after a delivery it does (the
     * reader will likely wait again); readiness with nobody owed the bytes turns it off, recorded in the state first,
     * so a wait published after that asks for it again and a wait published before it is read for here.
     */
    fun readable(): Boolean {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Waiting, ReadState.Abandoned -> return readFor()
                // Nobody asked: the loop leaves the channel to the reader, and the reader's next wait arms again.
                ReadState.Idle.Armed -> if (state.compareAndSet(now, ReadState.Idle.Unarmed)) return false
                aheadArmed -> if (dropInterestAhead()) return false
                ReadState.Idle.Unarmed, is ReadState.Ahead, ReadState.Finished, is ReadState.Failed -> return false
            }
        }
    }

    /**
     * Loop thread, having seen [aheadArmed]: records read interest off. The bytes ahead may be others than the ones seen
     * (the reader took those and left new ones unread meanwhile): the state moves and the [slot] stays, so no bytes do.
     */
    internal fun dropInterestAhead(): Boolean = state.compareAndSet(aheadArmed, aheadUnarmed)

    /** Loop thread: reads for the reader that waits or gave up. Returns whether read interest stays on. */
    private fun readFor(): Boolean {
        val buffer = buffers.take()
        val n =
            try {
                channel.read(buffer.jvmBytes)
            } catch (e: IOException) {
                buffers.giveBack(buffer)
                end(ReadState.Failed(wrapJvmException(e)))
                return false
            }
        if (n == 0) {
            buffers.giveBack(buffer)
            return true
        }
        if (n < 0) {
            buffers.giveBack(buffer)
            end(ReadState.Finished)
            return false
        }
        // A full chunk likely left more queued: the reader takes it inline, so interest goes off rather than wake the
        // loop again for bytes the reader will have taken. A short one drained the channel: interest stays for the next wait.
        val ahead = if (n < buffer.capacity) aheadArmed else aheadUnarmed
        buffer.resetForRead()
        return deliver(buffer, ahead) && ahead === aheadArmed
    }

    /**
     * Loop thread: parks [buffer] read ahead in [ahead] and wakes a waiting reader, which takes it itself. Returns
     * false when the seat had closed meanwhile and the bytes were dropped.
     */
    private fun deliver(
        buffer: PlatformBuffer,
        ahead: ReadState.Ahead,
    ): Boolean {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Waiting, ReadState.Abandoned -> {
                    slot.buffer = buffer
                    if (state.compareAndSet(now, ahead)) {
                        if (now is ReadState.Waiting) wake.wake(now.reader)
                        return true
                    }
                }
                // Closed meanwhile: nobody will take these bytes.
                ReadState.Finished, is ReadState.Failed -> {
                    buffers.giveBack(buffer)
                    return false
                }
                // Only a reader leaves Ahead for Idle, and the loop reads only while one is owed bytes: never these.
                is ReadState.Idle, is ReadState.Ahead -> throw ReadOutOfTurn()
            }
        }
    }

    /** Any thread: the stream ended or failed. A waiting reader is woken to learn it; bytes read ahead go back to their source. */
    private fun end(end: ReadState) {
        while (true) {
            val now = state.get()
            when (now) {
                ReadState.Finished, is ReadState.Failed -> return
                else -> if (!state.compareAndSet(now, end)) continue
            }
            when (now) {
                is ReadState.Waiting -> wake.wake(now.reader)
                is ReadState.Ahead -> buffers.giveBack(slot.buffer)
                else -> Unit
            }
            return
        }
    }

    /** Any thread: the channel failed or closed with [cause]. */
    fun fail(cause: Throwable) = end(ReadState.Failed(cause))

    /**
     * Reader only, after a read: [buffer]'s unread rest is the next read's, before anything the channel holds. The read
     * left the state [ReadState.Idle] and the loop reads only for a waiting reader, so nobody else fills the [slot] now;
     * read interest stays as it is. A stream that failed meanwhile takes nothing more: the buffer goes back to its source.
     */
    fun unread(buffer: PlatformBuffer) {
        while (true) {
            when (val now = state.get()) {
                is ReadState.Idle -> {
                    slot.buffer = buffer
                    val ahead =
                        when (now) {
                            ReadState.Idle.Armed -> aheadArmed
                            ReadState.Idle.Unarmed -> aheadUnarmed
                        }
                    if (state.compareAndSet(now, ahead)) return
                }
                ReadState.Finished, is ReadState.Failed -> {
                    buffers.giveBack(buffer)
                    return
                }
                is ReadState.Waiting, ReadState.Abandoned, is ReadState.Ahead -> throw UnreadOutOfTurn()
            }
        }
    }
}
