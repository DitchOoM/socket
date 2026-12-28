@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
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

    /**
     * The number of the last late gather the platform has copied. Only from then on may anyone else end it, its own completion included:
     * until then the thread that sends it owns it, and says the copy is made ([PackingWriter.gatherCopied]).
     */
    private val lateCopied = AtomicLong(0L)

    /** What the platform said of the link itself, apart from any send ([linkFailed]). */
    private sealed interface Link {
        data object Up : Link

        class Failed(
            val cause: Throwable,
        ) : Link
    }

    private val link = AtomicReference<Link>(Link.Up)

    /** The bytes of the late gather in flight; set before [lateSeq] is, read after it. */
    private var lateBytes = 0L

    /** The bytes of each send in the platform, by its number: at most [maxEarlySends] early and one late are, so eight slots never collide. */
    private val sizes = AtomicLongArray(SIZE_SLOTS)

    /** Bytes the platform took (or is taking) and has not answered: what a link that closes now would still owe the peer from its queue. */
    private val held = AtomicLong(0L)

    /** Bytes in the platform's queue now: sent from our side and not yet completed by it. Any thread. */
    val bytesInPlatform: Long get() = held.load()

    private val failed = AtomicReference<Throwable?>(null)

    /** Whether the platform could start every send: past one it could not, the link may stand and be read, but its writes have a part missing. */
    private sealed interface Starts {
        data object All : Starts

        class Refused(
            val cause: Throwable,
        ) : Starts
    }

    private val starts = AtomicReference<Starts>(Starts.All)

    /** Records that the link was ended on purpose, before the platform's own failure for it: the writers it fails see [cause], not the platform's. */
    fun end(cause: Throwable) {
        failed.compareAndSet(null, cause).let { }
    }

    /** What an earlier send failed with, if one did: the next read or write answers it. */
    fun failure(): Throwable? = failed.load()

    /**
     * The platform says the link failed with [cause], which it may do without answering the sends it holds: the writers that wait for one
     * fail now, and so does every later write. A send's own answer may still come and changes nothing for them. Not a [failure]: the
     * next read takes what arrived before the link failed, and then the link's own end. From any thread.
     */
    fun linkFailed(cause: Throwable) {
        if (!link.compareAndSet(Link.Up, Link.Failed(cause))) return
        writer.close(cause)
        // Stored before the number is read, and gather() stores the number before it reads this: one of the two sees the other.
        failLate(lateCopied.load(), cause)
    }

    /** Only up: a gather slow to come here after its completion ran must not hide the number of the late gather that followed it. */
    private fun copied(number: Long) {
        while (true) {
            val seen = lateCopied.load()
            if (seen >= number || lateCopied.compareAndSet(seen, number)) return
        }
    }

    private fun failLate(
        number: Long,
        cause: Throwable,
    ) {
        if (number != 0L && lateSeq.compareAndSet(number, 0L)) writer.gatherFailed(cause)
    }

    /** The close that waits for the sends in flight: [sent] once all are answered, [progress] at every answer. */
    private class Closing(
        val sent: CompletableDeferred<Unit>,
        val progress: () -> Unit,
    )

    private val closing = AtomicReference<Closing?>(null)

    /**
     * Completes once the platform has answered every send started so far (at once when none is in flight): what a close
     * drains in the background before it cancels the connection, because a platform that cancels drops the sends it has not
     * yet written to the socket, and a write that returned owes its bytes to the peer. A connection that fails may
     * leave sends unanswered until it is cancelled. [progress] runs at every answer until then, on the platform's thread; it must not block. For the one caller that
     * closes the link.
     */
    fun whenSent(progress: () -> Unit = {}): CompletableDeferred<Unit> {
        val sent = CompletableDeferred<Unit>()
        // Published before the count is read, and the count is moved before the waiter is read: one of the two sees the other.
        closing.store(Closing(sent, progress))
        if (outstanding.load() == 0) sent.complete(Unit)
        return sent
    }

    /**
     * For a graceful close: the writes with nothing out fail with [cause], and this completes once the platform answered every send, those of a
     * message in several gathers that go on after the close included. It fails when a part of that is not out and never will be: then no end
     * may follow. [progress] runs at every answer.
     */
    fun allSent(
        cause: Throwable,
        progress: () -> Unit = {},
    ): CompletableDeferred<Unit> {
        val owed = CompletableDeferred<Unit>()
        whenSent(progress)
        // Asked again once the last gather is a send: the answers until then were not all of them.
        writer.finish(cause) {
            whenSent(progress).invokeOnCompletion {
                val ended = failed.load()
                val begun = starts.load()
                when {
                    ended != null -> owed.completeExceptionally(ended)
                    begun is Starts.Refused -> owed.completeExceptionally(begun.cause)
                    else -> owed.complete(Unit)
                }
            }
        }
        return owed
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
            outstanding.incrementAndFetch().let { }
            val seq = started.incrementAndFetch()
            sizes.storeAt((seq and SLOT_MASK).toInt(), total)
            held.addAndFetch(total).let { }
            if (!early) {
                lateBytes = total
                lateSeq.store(seq)
            }
            if (!platform.send(from, n, total)) {
                // No completion will come for it: its number goes back, and it is not the late gather.
                outstanding.decrementAndFetch().let { }
                held.addAndFetch(-total).let { }
                started.decrementAndFetch().let { }
                lateSeq.store(0L)
                val why = TransportException(IoFault.SendAllocationFailed(total.bytes))
                starts.store(Starts.Refused(why))
                writer.gatherFailed(why)
                return
            }
            // A late gather's writers are answered by its completion, or by the link's failure. A caller of theirs that gave up may leave now.
            if (!early) {
                writer.gatherCopied()
                copied(seq)
                when (val now = link.load()) {
                    is Link.Failed -> failLate(seq, now.cause)
                    Link.Up -> Unit
                }
                // A completion that came before the copy was told left the gather to this thread; one that comes from here on ends it itself.
                if (completions.load() < seq || !lateSeq.compareAndSet(seq, 0L)) return
                val ended = failed.load()
                if (ended != null) return writer.gatherFailed(ended)
            }
            // The platform holds the bytes now: these writes are over, and what queued meanwhile goes next.
            if (!writer.advance(total)) return
            from = writer.stagedFirst
            n = writer.stagedCount
        }
    }

    /** The platform answered the oldest send: [cause] when it failed. From any thread. */
    fun completed(cause: Throwable?) {
        val number = completions.incrementAndFetch()
        held.addAndFetch(-sizes.loadAt((number and SLOT_MASK).toInt())).let { }
        outstanding.decrementAndFetch().let { }
        // Before a close is told that all is answered: it asks this whether all of it is out.
        val firstFailure = cause != null && failed.compareAndSet(null, cause)
        // Read again, not taken from the decrement: a send may have started since, and then its completion is the one that ends the wait.
        val close = closing.load()
        if (close != null) {
            close.progress()
            if (outstanding.load() == 0) close.sent.complete(Unit)
        }
        if (firstFailure) {
            // No gather's writers wait on an early send: the next write answers it, and queued ones now.
            writer.close(cause)
        }
        // Counted before this is read, and the sender stores its copy before it reads the count: one of the two sees the other.
        // A close that waits for all of it is not let go by the answer above while this gather is out: it waits for its writers ([allSent]).
        @Suppress("TOLD_TOO_EARLY")
        if (number <= lateCopied.load() && number == lateSeq.load() && lateSeq.compareAndSet(number, 0L)) {
            val ended = failed.load()
            if (ended != null) writer.gatherFailed(ended) else writer.gatherDone(lateBytes)
        }
    }

    override fun takenCancelled() = Unit

    internal companion object {
        const val MAX_EARLY_SENDS = 4
        private const val SIZE_SLOTS = 8
        private const val SLOT_MASK = 7L
        const val MAX_EARLY_BYTES = 64L * 1024
    }
}
