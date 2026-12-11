@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.io.GatherSink
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration

/**
 * What an [EarlySendSink] hands its gathers to: a platform send that COPIES the bytes before [send] returns (so the
 * writers' buffers are theirs again at once) and answers its end, once per send, in the order the sends started, through
 * [EarlySendSink.completed].
 */
internal interface CopyingSend {
    /** Copies the unsent bytes of the [count] writes from [first] (their [total]) and starts one send; false when none could start. */
    fun send(
        first: PendingWrite,
        count: Int,
        total: Long,
    ): Boolean
}

/**
 * A [PackingWriter]'s sink for a link whose send takes a copy of the bytes (`nw_connection_send`): a write completes when
 * the platform has taken its bytes, like POSIX `send` or a NIO write that returns, and not when the platform later
 * reports the send done. A send that fails after its write returned is recorded and ends the writer: the next write
 * answers it as its failure, and [failure] is what the next read answers.
 *
 * Backpressure holds. At most [maxEarlySends] sends are early (each of at most [maxEarlyBytes], so at most
 * `maxEarlySends * maxEarlyBytes` of copies are in the platform on their behalf); the gather that would pass either bound is
 * LATE: its writers wait for the platform's completion of it, which in order follows every earlier send's, and the link
 * starts no other gather until then. The bound is on sends and on bytes together because one bounds the memory a fast
 * producer parks in the platform and the other the count of sends it keeps in flight; the sizes are the platform's own
 * socket-buffer scale, so a producer that outruns the peer parks within a few hundred KiB, as it did when one send at a time
 * was allowed.
 */
internal open class EarlySendSink(
    private val platform: CopyingSend,
    private val maxEarlySends: Int = MAX_EARLY_SENDS,
    private val maxEarlyBytes: Long = MAX_EARLY_BYTES,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** Sends the platform has not answered: incremented before a send starts by the queue's owner, decremented by [completed]. */
    private val outstanding = AtomicInt(0)

    /** Sends started, successfully, in order: the number the send now starting will have. Moved by the queue's owner only. */
    private val started = AtomicLong(0L)

    /** Completions the platform has made, in order: the number of the send each answers. */
    private val completions = AtomicLong(0L)

    /**
     * The number of the late gather in flight, whose writers wait for the completion with that number; 0 when none is.
     * Identified by number and not by a count reaching zero: a completion that brought the count to zero and was slow to look
     * would otherwise take a later late gather's flag for its own.
     */
    private val lateSeq = AtomicLong(0L)

    /** The bytes of the late gather in flight; set before [lateSeq] is, read after it. */
    private var lateBytes = 0L

    private val failed = AtomicReference<Throwable?>(null)

    /** What an earlier send failed with, if one did: the next read or write answers it. */
    fun failure(): Throwable? = failed.load()

    private val idle = AtomicReference<CompletableDeferred<Unit>?>(null)

    /**
     * Completes once the platform has answered every send started so far (at once when none is in flight): what a close
     * waits for, because a platform that cancels its connection drops the sends it has not yet written to the socket, and a
     * write that returned owes its bytes to the peer. For the one caller that closes the link.
     */
    fun whenSent(): CompletableDeferred<Unit> {
        val sent = CompletableDeferred<Unit>()
        // Published before the count is read, and the count is moved before the waiter is read: one of the two sees the other.
        idle.store(sent)
        if (outstanding.load() == 0) sent.complete(Unit)
        return sent
    }

    /**
     * What a close does before it cancels the connection: waits until the platform has answered every send in flight, at most
     * [bound] (the write policy's deadline, exactly as a write under it would wait). An infinite [bound] waits until the
     * platform has sent everything or the connection fails, which answers every send too. The caller's cancellation ends the
     * wait at once. What is unsent when a finite bound passes is dropped by the cancel that follows.
     */
    suspend fun awaitSent(
        bound: Duration,
        timer: DeadlineTimer,
    ) {
        val sent = whenSent()
        if (sent.isCompleted) return
        if (bound.isInfinite()) sent.await() else sent.awaitWithin(bound, timer)
    }

    /** Sends in the platform now, for tests and counters. */
    val sendsOutstanding: Int get() = outstanding.load()

    /** Whether a gather of [total] bytes is early: within both bounds. Open for the model check's control only. */
    internal open fun isEarly(total: Long): Boolean = total <= maxEarlyBytes && outstanding.load() < maxEarlySends

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        var from = first
        var n = count
        while (true) {
            var total = 0L
            var w = from
            for (i in 0 until n) {
                total += w.unsent
                if (i + 1 < n) w = w.nextInBatch!!
            }
            val early = isEarly(total)
            outstanding.incrementAndFetch()
            val seq = started.incrementAndFetch()
            if (!early) {
                lateBytes = total
                lateSeq.store(seq)
            }
            if (!platform.send(from, n, total)) {
                // No completion will come for it: its number goes back, and it is not the late gather.
                outstanding.decrementAndFetch()
                started.decrementAndFetch()
                lateSeq.store(0L)
                writer.gatherFailed(SocketIOException("Could not allocate a $total-byte send"))
                return
            }
            // A late gather's writers are answered by its completion, which may already have run.
            if (!early) return
            // The platform holds the bytes now: these writes are over, and what queued meanwhile goes next.
            if (!writer.advance(total)) return
            from = writer.stagedFirst
            n = writer.stagedCount
        }
    }

    /** The platform answered the oldest send: [cause] when it failed. From any thread. */
    fun completed(cause: Throwable?) {
        val number = completions.incrementAndFetch()
        outstanding.decrementAndFetch()
        // Read again, not taken from the decrement: a send may have started since, and then its completion is the one that ends the wait.
        if (outstanding.load() == 0) idle.load()?.complete(Unit)
        if (cause != null && failed.compareAndSet(null, cause)) {
            // No gather's writers wait on an early send: the next write answers it, and queued ones now.
            writer.close(cause)
        }
        if (number == lateSeq.load() && lateSeq.compareAndSet(number, 0L)) {
            val ended = failed.load()
            if (ended != null) writer.gatherFailed(ended) else writer.gatherDone(lateBytes)
        }
    }

    override fun takenCancelled() = Unit

    internal companion object {
        const val MAX_EARLY_SENDS = 4
        const val MAX_EARLY_BYTES = 64L * 1024
    }
}
