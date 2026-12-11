@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.io.GatherSink
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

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
internal class EarlySendSink(
    private val platform: CopyingSend,
    private val maxEarlySends: Int = MAX_EARLY_SENDS,
    private val maxEarlyBytes: Long = MAX_EARLY_BYTES,
) : GatherSink {
    lateinit var writer: PackingWriter

    /** Sends the platform has not answered: incremented before a send starts by the queue's owner, decremented by [completed]. */
    private val outstanding = AtomicInt(0)

    /** A late gather is in flight: its writers wait for the completion that brings [outstanding] to zero. */
    private val late = AtomicBoolean(false)

    /** The bytes of the late gather in flight; set before [late] is, read after it. */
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

    /** Sends in the platform now, for tests and counters. */
    val sendsOutstanding: Int get() = outstanding.load()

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
            val early = total <= maxEarlyBytes && outstanding.load() < maxEarlySends
            // Counted before the flag, so an earlier send's completion that finds the count at zero is never taken for this one's.
            outstanding.incrementAndFetch()
            if (!early) {
                lateBytes = total
                late.store(true)
            }
            if (!platform.send(from, n, total)) {
                outstanding.decrementAndFetch()
                late.store(false)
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
        val left = outstanding.decrementAndFetch()
        if (left == 0) idle.load()?.complete(Unit)
        if (cause != null && failed.compareAndSet(null, cause)) {
            // No gather's writers wait on an early send: the next write answers it, and queued ones now.
            writer.close(cause)
        }
        if (left == 0 && late.compareAndSet(true, false)) {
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
