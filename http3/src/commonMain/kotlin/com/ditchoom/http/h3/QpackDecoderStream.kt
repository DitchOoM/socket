@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One request stream's field sections as the peer's encoder counts them. They are acknowledged (RFC 9204 §4.4.1) until the stream
 * is abandoned, then cancelled, once (§4.4.2), and never acknowledged again: to acknowledge what a cancellation let go is a
 * connection error. [QpackDecoderStream] is the one that asks, as it writes, so what it says is in the order it says it.
 */
internal class StreamSections(
    val streamId: Http3StreamId,
) {
    private val state = AtomicInt(ACKNOWLEDGED)

    /** Whether the stream was abandoned: its cancellation is written or owed, and an acknowledgment is no longer true. */
    val abandoned: Boolean get() = state.load() == CANCELLED

    /** True once: the caller owes the stream's cancellation. */
    fun abandon(): Boolean = state.compareAndSet(ACKNOWLEDGED, CANCELLED)

    private companion object {
        const val ACKNOWLEDGED = 0
        const val CANCELLED = 1
    }
}

/**
 * The most cancellations that wait for room on the decoder stream. They wait only once the peer gives no credit and QUIC's own queue for the
 * stream is full (64 KiB, some 20,000 of them), so a peer that reads the stream, or lets go of all the requests it may have open, never comes near.
 */
internal const val MOST_CANCELLATIONS_OWED = 4096

/** Instead of a count of what is owed, once it was one too many. */
private const val TOO_MANY = -1

/**
 * The QPACK decoder stream (RFC 9204 §4.4): the one thing that writes it, holding both its write lock
 * **and** the acknowledgment accounting that has to be ordered with those writes.
 *
 * ## Why an owner
 *
 * The decoder stream is a single QUIC stream, so its writes must be serialized, and the acknowledgment
 * accounting must be atomic with each write. A lock the caller owns and passes in cannot guarantee
 * either: nothing in the type system pairs a stream with its lock, and correctness would depend on
 * every caller passing the right one.
 *
 * Here there is one lock, it is not a parameter, and it cannot be mismatched: the object that holds
 * the count is the object that does the write.
 *
 * ## The rule this exists to keep
 *
 * [QpackAcknowledgments] counts both instructions that advance the peer's Known Received Count, so that neither counts
 * an insertion the other did. Which of them goes first is a race between a section and the encoder stream.
 *
 * The lock is held across the write on purpose: the count is only correct if the order instructions
 * reach the wire is the order they were accounted for. Computing under a lock and writing outside it
 * reintroduces the same race one level down.
 *
 * ## Subclassing, not a callback
 *
 * [write] is `protected abstract` rather than a constructor lambda so the accounting above lives in
 * exactly one place: a test double overrides [write] to record and therefore exercises the *real*
 * rule, instead of reimplementing it and agreeing with itself.
 *
 * ## Cancellations are owed, never waited for
 *
 * A stream is abandoned from places that do not suspend, and the peer decides when there is credit to say so. [abandoned]
 * therefore only notes the stream; one coroutine of [scope], alive only while something is owed, writes them all. A peer that lets
 * [MOST_CANCELLATIONS_OWED] of them wait ends its connection (RFC 9114 section 10.5).
 */
internal abstract class QpackDecoderStream(
    private val scope: CoroutineScope,
) : ReceiveAbandoned {
    private val lock = Mutex()

    // The abandoned streams whose cancellation is not written yet: one small entry a stream, at most [MOST_CANCELLATIONS_OWED].
    private val owed = Channel<StreamSections>(Channel.UNLIMITED)

    // How many of them the writer still has to write; whoever raises it from zero starts the writer. [TOO_MANY] once there was one more than
    // [MOST_CANCELLATIONS_OWED]: the connection ends, and nothing is owed on it any more.
    private val owing = AtomicInt(0)

    /**
     * What the peer's encoder has been told of. Only ever advanced after a write actually reached the wire, which is what
     * [DecoderStreamWrite] exists to make [write] say rather than imply.
     */
    private val acknowledgments = QpackAcknowledgments()

    /**
     * Put one decoder-stream instruction on the wire. Called under the lock, in accounting order.
     *
     * Returns what happened, because the accounting depends on it and a `Unit` return cannot tell
     * "wrote" from "silently did not". Both subclasses have a path that writes nothing and raises
     * nothing: the client swallows the transport's close exception (the ack is moot
     * once the connection is gone) and the server returns early when its decoder stream is not open
     * yet. Under a `Unit` contract both of those advance [acknowledgments] past instructions
     * the peer never received, and every later increment is short by that much — silently, since a
     * Known Received Count that lags is not a protocol error, just permanently degraded compression.
     * The connection-gone case is harmless; the not-open-yet case is on a live connection.
     */
    protected abstract suspend fun write(instruction: QpackDecoderInstruction): DecoderStreamWrite

    /**
     * Our own code threw [bug] as a cancellation was written, which is no end of the connection's: fails [scope] with it. A role
     * that has its connection at hand closes that first.
     */
    protected open suspend fun broke(bug: Throwable): Nothing = throw bug

    /** The peer let more than [MOST_CANCELLATIONS_OWED] cancellations wait for its credit: ends the connection with [violation]. Called once, in [scope]. */
    protected abstract suspend fun ends(violation: Http3Violation)

    /**
     * Acknowledge a field section of [sections]' stream, recording the insertions its [requiredInsertCount] implicitly covers.
     * Writes nothing for a stream that was abandoned: asked under the lock its cancellation is written under, so an
     * acknowledgment never follows one. The insertions are then told by [reportInsertsUpTo].
     */
    suspend fun acknowledgeSection(
        sections: StreamSections,
        requiredInsertCount: InsertCount,
    ) = withOwnedLock {
        if (sections.abandoned) return@withOwnedLock
        if (write(QpackDecoderInstruction.SectionAck(sections.streamId)) is DecoderStreamWrite.NotSent) return@withOwnedLock
        acknowledgments.sent(requiredInsertCount)
    }

    /**
     * Tell the peer's encoder we have processed insertions up to [upTo], as a delta against what it
     * already knows. Writes nothing when an acknowledgment has already carried the count that far — an
     * Increment of zero is itself a decoder-stream error (§4.4.3).
     */
    suspend fun reportInsertsUpTo(upTo: InsertCount) =
        withOwnedLock {
            val increment = acknowledgments.incrementTo(upTo) ?: return@withOwnedLock
            if (write(increment) is DecoderStreamWrite.NotSent) return@withOwnedLock
            // Only after a write that reached the wire: one that did not never reached the peer, so
            // its count did not move.
            acknowledgments.sent(upTo)
        }

    /** Tells the peer's encoder, once a stream, that what [sections] referenced is let go (§4.4.2). Never suspends. */
    final override fun abandoned(sections: StreamSections) {
        if (!sections.abandon()) return
        while (true) {
            val before = owing.load()
            if (before == TOO_MANY) return
            if (before == MOST_CANCELLATIONS_OWED) {
                if (!owing.compareAndSet(before, TOO_MANY)) continue
                // Not at once: this may be told with a lock held that the connection's end takes.
                scope.launch { ends(Http3Violation.Abuse.TooManyCancellationsOwed(MOST_CANCELLATIONS_OWED)) }
                return
            }
            if (!owing.compareAndSet(before, before + 1)) continue
            owed.trySend(sections)
            if (before == 0) scope.launch(start = CoroutineStart.UNDISPATCHED) { writeOwed() }
            return
        }
    }

    /** One is written: whether another waits. */
    private fun oneLess(): StillOwed {
        while (true) {
            val before = owing.load()
            if (before == TOO_MANY) return StillOwed.Nothing
            if (owing.compareAndSet(before, before - 1)) return if (before > 1) StillOwed.More else StillOwed.Nothing
        }
    }

    private enum class StillOwed { More, Nothing }

    private suspend fun writeOwed() {
        do {
            val sections = owed.receive()
            try {
                // Carries no count, but still takes the lock: it is a write on the same single-writer stream,
                // and interleaving its bytes with an acknowledgment's would corrupt both.
                withOwnedLock { write(QpackDecoderInstruction.StreamCancellation(sections.streamId)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // The decoder stream may be gone, with the connection or alone: there is no encoder left to tell.
                if (!alreadyGone(e)) broke(e)
            }
        } while (oneLess() == StillOwed.More)
    }

    /**
     * Hold the lock, naming the current coroutine as its **owner**.
     *
     * The lock is held across [write], which a subclass supplies, so a `write` that re-entered this
     * object would otherwise deadlock on itself in silence. With an owner, `kotlinx.coroutines.Mutex`
     * fails that acquisition immediately with `IllegalStateException` instead. Nothing does it today —
     * both implementations put bytes on a QUIC stream — and this is what keeps it that way loudly. Giving
     * the write a subclass to live in widens the surface the guard protects rather than removing the
     * hazard.
     */
    private suspend inline fun <T> withOwnedLock(crossinline body: suspend () -> T): T =
        lock.withLock(currentCoroutineContext()[Job]) { body() }
}

/**
 * Whether a decoder-stream instruction reached the wire — the return of [QpackDecoderStream.write].
 *
 * Typed rather than a `Boolean` so the reason survives to whoever reads the code next: the two
 * not-sent cases have opposite consequences, and only one of them is benign.
 */
internal sealed interface DecoderStreamWrite {
    /** The bytes are on the stream. The accounting may advance. */
    data object Sent : DecoderStreamWrite

    /** Nothing was written; [why] says which case, and the accounting must not move. */
    data class NotSent(
        val why: NotSentReason,
    ) : DecoderStreamWrite

    /** Why a decoder-stream write produced no bytes. */
    sealed interface NotSentReason {
        /**
         * The connection is gone, so the acknowledgment is moot — there is no peer left to
         * desynchronize from. The benign case.
         */
        data class ConnectionClosed(
            val cause: Throwable,
        ) : NotSentReason

        /**
         * The decoder stream has not been opened yet. **Not** benign: the connection is live, and
         * anything that advanced the count here would leave the peer's Known Received Count
         * permanently short with no error anywhere.
         */
        data object StreamNotOpen : NotSentReason
    }
}

/** Told that a request stream's reading ended before the stream's end, for the QPACK Stream Cancellation it owes (RFC 9204 §2.2.2.2). Never suspends. */
internal fun interface ReceiveAbandoned {
    fun abandoned(sections: StreamSections)

    companion object {
        /** No dynamic table, so nothing to cancel. */
        val Nobody = ReceiveAbandoned { }
    }
}
