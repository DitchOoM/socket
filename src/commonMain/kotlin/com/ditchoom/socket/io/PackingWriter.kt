package com.ditchoom.socket.io

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a [PackingWriter] writes through: one gather write of several writes' bytes, in order, with one completion.
 * Platforms: a gathering `AsynchronousSocketChannel.write`, one `nw_connection_send` of the bytes concatenated,
 * `cork`/`uncork` around `socket.write` on Node, `writev` through io_uring.
 */
internal interface GatherSink {
    /**
     * Writes the unsent bytes of the [count] writes from [first] (following [PendingWrite.nextInBatch]) as one gather,
     * in order: each write's [PendingWrite.unsentFrom] and [PendingWrite.unsent]. Then calls
     * [PackingWriter.gatherDone] with the bytes written (fewer than asked is allowed) or [PackingWriter.gatherFailed],
     * exactly once, from any thread. Whether a buffer's position moves is the platform's: the writer never reads it.
     */
    fun gather(
        first: PendingWrite,
        count: Int,
    )

    /** A caller whose bytes are in the gather now in flight stopped waiting. */
    fun takenCancelled()
}

/**
 * Opportunistic packing: a write goes out at once when the link is free; while a gather is in flight, writes queue,
 * and when it completes everything queued goes in ONE gather. Better than Nagle: nothing waits for an ack or a
 * timer, and a lone write is never delayed. Order is the order the writes queued.
 *
 * Lock-free: a write is one compare-and-set on [queue]; the gather's completion drains it. The completion that finds
 * nothing queued sets the queue idle in the same compare-and-set that saw it empty, so a write queued at that moment
 * is either taken or starts the next gather itself; no write waits for a wake-up that never comes.
 *
 * Allocation-free for a [PendingWrite] its owner reuses (the transport pump's); [write] allocates one per call.
 *
 * A write still queued when its caller is cancelled is skipped and its bytes are never touched. A write whose bytes
 * are in the gather in flight cannot be taken back: the sink decides (closes the link where the gather reads the
 * caller's memory, as a cancelled write always did; nothing where the bytes were copied at the start).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PackingWriter(
    private val sink: GatherSink,
    /** Resumes a suspended caller from the completing thread (on JVM, never running the caller's code there). */
    private val resume: WriterResume,
) {
    private val queue = PackingQueue()

    // Owned by whoever holds the queue busy: the starter, then each completion in turn.
    private var batchHead: PendingWrite? = null
    private var batchCount = 0

    /** Taken from the queue, in order, not yet in a gather. */
    private var rest: PendingWrite? = null

    /**
     * Writes all of [buffer]'s remaining bytes, packed with whatever else is owed. Answers how many. Whether [buffer]'s
     * position moved is the sink's: a channel that moves it (NIO) has; otherwise the caller moves it on success.
     */
    suspend fun write(buffer: ReadBuffer): Int {
        val total = buffer.remaining()
        if (total == 0) return 0
        val write = SuspendedWrite(buffer, resume)
        // Resumed with Unit, not the count, and given up in a catch on the caller's thread, not in a cancellation
        // handler: a boxed count, or the record kotlinx keeps of a handler, would be an allocation on the completing
        // thread per write. A gather skips a write whose caller is already cancelled, as the handler did.
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                write.cont = cont
                submit(write)
            }
        } catch (cancelled: CancellationException) {
            cancelled(write)
            throw cancelled
        }
        return total
    }

    /** Queues [write] (armed, with bytes remaining), or starts a gather with it when the link is free. */
    fun submit(write: PendingWrite) {
        when (val offered = queue.offer(write)) {
            Offered.Start -> {
                write.take()
                batchHead = write
                batchCount = 1
                sink.gather(write, 1)
            }
            Offered.Queued -> Unit
            is Offered.Refused -> if (write.completeAny()) write.failed(offered.cause)
        }
    }

    /** The gather in flight wrote [written] bytes, from the front of its batch. */
    fun gatherDone(written: Long) {
        if (advance(written)) sink.gather(batchHead!!, batchCount)
    }

    /**
     * As [gatherDone], for a sink that writes the next gather itself rather than be called for it: true when a next
     * gather is owed ([stagedFirst], [stagedCount]: the rest of a partly written batch, or what queued meanwhile) and
     * the caller still owns the queue; false when the queue went idle (or closed), after which the caller must not
     * touch this writer's batch again, since the next write may already own it.
     */
    fun advance(written: Long): Boolean {
        var w = batchHead
        var n = batchCount
        var left = written
        while (n > 0) {
            val at = w!!
            val step = minOf(left, at.unsent.toLong()).toInt()
            at.sent += step
            left -= step
            if (at.unsent > 0) break
            val next = at.nextInBatch
            if (at.complete()) at.written()
            w = next
            n--
        }
        if (n > 0) {
            // Partly written: the rest of the same batch goes first, in order.
            batchHead = w
            batchCount = n
            return true
        }
        batchHead = null
        return stageNext()
    }

    /** The first write of the gather owed. Only for the queue's owner, after [advance] said one is owed, or in [GatherSink.gather]. */
    val stagedFirst: PendingWrite get() = batchHead!!

    /** How many writes from [stagedFirst] the gather owed carries. */
    val stagedCount: Int get() = batchCount

    /** The gather in flight failed: the link is broken, so every write it holds or owes fails with [cause]. */
    fun gatherFailed(cause: Throwable) {
        failChain(batchHead, batchCount, cause)
        batchHead = null
        batchCount = 0
        failChain(rest, Int.MAX_VALUE, cause)
        rest = null
        failChain(queue.close(cause), Int.MAX_VALUE, cause)
    }

    /** The link closed: writes still queued fail with [cause]; a gather in flight fails through its sink. */
    fun close(cause: Throwable) {
        failChain(queue.close(cause), Int.MAX_VALUE, cause)
    }

    /** Stages the next batch from what is queued: true when one is staged, false when the queue went idle or closed. */
    private fun stageNext(): Boolean {
        while (true) {
            var w = rest
            if (w == null) {
                when (val drained = queue.drain()) {
                    is PendingWrite -> w = drained
                    // Idle: nothing was queued, and the next write starts its own gather. Closed: queued writes failed.
                    else -> return false
                }
            }
            var head: PendingWrite? = null
            var tail: PendingWrite? = null
            var count = 0
            while (w != null && count < MAX_BATCH) {
                val next = w.nextInBatch
                // Its caller gave up while it was queued: skipped, its bytes never touched.
                if (w.callerGaveUp) {
                    w.cancel()
                } else if (w.take()) {
                    if (tail == null) head = w else tail.nextInBatch = w
                    tail = w
                    count++
                }
                w = next
            }
            rest = w
            if (tail != null) {
                tail.nextInBatch = w
                batchHead = head
                batchCount = count
                return true
            }
        }
    }

    private fun failChain(
        first: PendingWrite?,
        count: Int,
        cause: Throwable,
    ) {
        var w = first
        var n = count
        while (w != null && n > 0) {
            val next = w.nextInBatch
            if (w.completeAny()) w.failed(cause)
            w = next
            n--
        }
    }

    /** A caller stopped waiting for [write] (a deadline passed): skipped if still queued, else the sink decides. */
    internal fun giveUp(write: PendingWrite) = cancelled(write)

    private fun cancelled(write: PendingWrite) {
        if (write.cancel()) return
        if (write.isTaken) sink.takenCancelled()
    }

    internal companion object {
        /** IOV_MAX on Linux and Darwin: the most buffers one gather names. */
        const val MAX_BATCH = 1024
    }
}

/**
 * One write's bytes and its place in the queue. Its state moves once from QUEUED to TAKEN (in a gather) or
 * CANCELLED (skipped, bytes never touched), and from TAKEN (or QUEUED, when the link fails) to DONE; [arm] starts a
 * reused one over.
 */
@OptIn(ExperimentalAtomicApi::class)
internal abstract class PendingWrite : QueueTop() {
    abstract val buffer: ReadBuffer

    /** Bytes this write carries: [buffer]'s remaining when armed. */
    internal var total = 0
        private set

    /** Bytes of it written so far. Owned by whoever holds the queue busy. */
    internal var sent = 0

    /** Where in [buffer] the unsent bytes start: its position when armed plus [sent]. */
    internal val unsentFrom: Int get() = start + sent

    internal val unsent: Int get() = total - sent

    private var start = 0

    /** All of [buffer]'s bytes were written. Called once, from the completing thread. */
    abstract fun written()

    /** The link failed before all of [buffer] was written. Called once, from the failing thread. */
    abstract fun failed(cause: Throwable)

    /** What was on top when this was pushed: the next older write, or [BusyTop] at the bottom. Set before the push. */
    internal var below: QueueTop = BusyTop

    /** The next write in order once drained from the queue; the queue's own link is [below]. */
    internal var nextInBatch: PendingWrite? = null

    private val state = AtomicInt(QUEUED)

    internal val isTaken: Boolean get() = state.load() == TAKEN

    /** Whether the caller waiting on this write was cancelled: a queued write is then skipped, never taken. */
    internal open val callerGaveUp: Boolean get() = false

    /** Ready to submit with [buffer]'s remaining bytes; again, for a reused write, once its last submission is done. */
    fun arm() {
        start = buffer.position()
        total = buffer.remaining()
        sent = 0
        nextInBatch = null
        below = BusyTop
        state.store(QUEUED)
    }

    internal fun take(): Boolean = state.compareAndSet(QUEUED, TAKEN)

    internal fun cancel(): Boolean = state.compareAndSet(QUEUED, CANCELLED)

    internal fun complete(): Boolean = state.compareAndSet(TAKEN, DONE)

    /** Ends a write that is queued or taken; a cancelled or done one is left alone. */
    internal fun completeAny(): Boolean = state.compareAndSet(QUEUED, DONE) || state.compareAndSet(TAKEN, DONE)

    private companion object {
        const val QUEUED = 0
        const val TAKEN = 1
        const val CANCELLED = 2
        const val DONE = 3
    }
}

/**
 * How a [PackingWriter] resumes a suspended caller. An interface, not a lambda: a lambda's generic parameters would box
 * the [Result] on the completing thread for every write.
 */
internal fun interface WriterResume {
    fun resume(
        cont: CancellableContinuation<Unit>,
        result: Result<Unit>,
    )
}

/** A [PackingWriter.write] caller's write: resumes the caller with the bytes written or the failure. */
private class SuspendedWrite(
    override val buffer: ReadBuffer,
    private val resume: WriterResume,
) : PendingWrite() {
    /** Set before the write is submitted, in the suspension that waits for it. */
    lateinit var cont: CancellableContinuation<Unit>

    init {
        arm()
    }

    override val callerGaveUp: Boolean get() = cont.isCancelled

    override fun written() = resume.resume(cont, Result.success(Unit))

    override fun failed(cause: Throwable) = resume.resume(cont, Result.failure(cause))
}

/** The queue's top: idle, busy with nothing queued, the newest queued write (each pointing below), or closed. */
internal sealed class QueueTop

internal object IdleTop : QueueTop()

internal object BusyTop : QueueTop()

internal class ClosedTop(
    val cause: Throwable,
) : QueueTop()

/** What [PackingQueue.offer] made of a write. */
internal sealed interface Offered {
    /** The link was idle and is now busy with this write: the caller starts the gather. */
    data object Start : Offered

    /** A gather is in flight; this write goes in a later one. */
    data object Queued : Offered

    class Refused(
        val cause: Throwable,
    ) : Offered
}

/**
 * The lock-free core of [PackingWriter]: a stack of queued writes whose top also says whether a gather is in flight.
 * Idle with writes queued cannot be represented, which is what rules out the lost wake-up.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PackingQueue {
    private val top = AtomicReference<QueueTop>(IdleTop)

    fun offer(write: PendingWrite): Offered {
        while (true) {
            when (val t = top.load()) {
                IdleTop -> if (top.compareAndSet(IdleTop, BusyTop)) return Offered.Start
                is ClosedTop -> return Offered.Refused(t.cause)
                BusyTop, is PendingWrite -> {
                    write.below = t
                    if (top.compareAndSet(t, write)) return Offered.Queued
                }
            }
        }
    }

    /**
     * By the busy owner: everything queued, oldest first (linked by [PendingWrite.nextInBatch]); or [IdleTop] when
     * nothing was, and the queue is idle now; or the [ClosedTop].
     */
    fun drain(): QueueTop {
        while (true) {
            when (val t = top.load()) {
                BusyTop -> if (top.compareAndSet(BusyTop, IdleTop)) return IdleTop
                is ClosedTop -> return t
                IdleTop -> error("drain() without owning the queue")
                is PendingWrite -> if (top.compareAndSet(t, BusyTop)) return reverse(t)
            }
        }
    }

    /** Closes the queue for good. Answers the writes that were queued, oldest first, for the caller to fail. */
    fun close(cause: Throwable): PendingWrite? =
        when (val t = top.exchange(ClosedTop(cause))) {
            is PendingWrite -> reverse(t)
            IdleTop, BusyTop, is ClosedTop -> null
        }

    private fun reverse(newest: PendingWrite): PendingWrite {
        var older: QueueTop = newest
        var fifo: PendingWrite? = null
        while (older is PendingWrite) {
            val next = older.below
            older.nextInBatch = fifo
            fifo = older
            older = next
        }
        return fifo!!
    }
}
