package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.call.ReceiveStream
import com.ditchoom.sansio.call.Received
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume

/**
 * A response's content handed from the connection's lane to its caller without a copy: the lane [offer]s each piece
 * (its `ResponseEvents.piece`, never suspending) and [end]s once; the caller's [receiveEach] runs its handler on each
 * piece and releases the piece when the handler returns or throws. A piece held is a piece the connection has not got
 * back, so a slow handler is the backpressure: on HTTP/2 the stream's credit returns only on release, on HTTP/1.1 the
 * link's held bound stops the reads.
 *
 * One producer (the lane), one consumer (the caller); lock-free. One word holds the count of pieces offered and the
 * [ENDED] and [CLOSED] marks, so a piece offered as the caller closes is released by exactly one side. Pieces wait in
 * segments of [SEGMENT]; a consumed segment goes back to the producer, so steady state allocates nothing. Reused by its
 * exchange from call to call ([reset]).
 */
internal class BodyStream : ReceiveStream<ReadBuffer, Any> {
    private val word = AtomicLong(0L)
    private val waiter = AtomicReference<Continuation<Unit>>(Idle)
    private val spare = AtomicReference<Chain>(ChainEnd)

    /** How the content ended: written by the lane before it publishes [ENDED]. */
    private var ending: End<Any> = End.ByUs.Finished
    private val states = MutableStateFlow<StreamState<Any>>(StreamState.Open)
    private val cancelled: CompletionHandler = { wake() }

    // The producer's end (lane only).
    private var tail = Segment()
    private var tailAt = 0

    // The consumer's end (caller only).
    private var head = tail
    private var headAt = 0
    private var taken = 0L

    override val state: StateFlow<StreamState<Any>> get() = states

    /** Whether the content ended (read whole, reset, or cut); the lane offers nothing after. Any thread. */
    val isEnded: Boolean get() = word.load() and ENDED != 0L

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** A piece of the content, queued for the caller; released at once when the caller already closed. Lane only. */
    fun offer(piece: Kept) {
        if (word.load() and CLOSED != 0L) return piece.release()
        if (tailAt == SEGMENT) {
            val next = takeSpare()
            tail.next = next
            tail = next
            tailAt = 0
        }
        tail.items[tailAt] = piece
        tailAt++
        while (true) {
            val w = word.load()
            if (w and CLOSED != 0L) {
                // Closed before it was counted: the caller's drain stopped short of it, so it is ours to release.
                tailAt--
                tail.items[tailAt] = NoPiece
                return piece.release()
            }
            if (word.compareAndSet(w, w + ONE)) break
        }
        wake()
    }

    /**
     * The content is over with [end]. The first end counts. Lane only. Once [ENDED] is published the caller may return
     * and the stream be [reset] for the next call: after it, only a [wake] (harmless to a later waiter) touches it.
     */
    fun end(end: End<*>) {
        if (word.load() and ENDED != 0L) return
        // A version's codes are its own type (H1Code, H2Code); the stream carries them as they are.
        @Suppress("UNCHECKED_CAST")
        ending = end as End<Any>
        states.value = StreamState.Ended(ending)
        while (true) {
            val w = word.load()
            if (word.compareAndSet(w, w or ENDED)) break
        }
        wake()
    }

    /** Resumes a waiting caller: after a piece, an end, or the caller's cancellation. Any thread. */
    fun wake() {
        if (waiter.load() === Idle) return
        val w = waiter.exchange(Idle)
        if (w !== Idle) w.resume(Unit)
    }

    // ── the caller ───────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Runs [each] on every piece until the content ends, releasing each piece when [each] returns. What [each] throws,
     * or the caller's cancellation, closes the stream (every held piece released) and is rethrown.
     */
    override suspend fun receiveEach(each: FlowCollector<ReadBuffer>): End<Any> {
        val watch = watch()
        try {
            while (true) {
                val w = word.load()
                if (count(w) > taken) {
                    val piece = take()
                    try {
                        each.emit(piece.bytes)
                    } finally {
                        piece.release()
                    }
                    continue
                }
                if (w and ENDED != 0L) return ending
                await()
            }
        } catch (e: Throwable) {
            close()
            throw e
        } finally {
            watch.dispose()
        }
    }

    override suspend fun <R> receive(block: suspend (ReadBuffer) -> R): Received<R, Any> {
        val watch = watch()
        try {
            while (true) {
                val w = word.load()
                if (count(w) > taken) {
                    val piece = take()
                    try {
                        return Received.Value(block(piece.bytes))
                    } finally {
                        piece.release()
                    }
                }
                if (w and ENDED != 0L) return Received.Ended(ending)
                await()
            }
        } catch (e: Throwable) {
            close()
            throw e
        } finally {
            watch.dispose()
        }
    }

    /**
     * The caller is done: every piece offered and not taken is released now, and every later one by the lane as it
     * comes. Caller only; once, until [reset].
     */
    fun close() {
        var w: Long
        while (true) {
            w = word.load()
            if (w and CLOSED != 0L) return
            if (word.compareAndSet(w, w or CLOSED)) break
        }
        val offered = count(w)
        while (taken < offered) take().release()
    }

    /** Open again for the next call: the lane is done with this stream (it [end]ed, or never began). Caller only. */
    fun reset() {
        val w = word.load()
        word.store(count(w) shl FLAG_BITS)
        ending = End.ByUs.Finished
        states.value = StreamState.Open
    }

    /** Wakes a waiting caller when its job is cancelled, so it leaves at once: one handle per call, none per piece. */
    @OptIn(InternalCoroutinesApi::class)
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun watch(): DisposableHandle =
        currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true, handler = cancelled)
            ?: NonDisposableHandle

    /** Waits for a piece, an end or a [wake]: allocates nothing (inline, so the continuation is the caller's frame). */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun await() {
        suspendCoroutineUninterceptedOrReturn<Unit> { c ->
            val resumable = c.intercepted()
            waiter.store(resumable)
            val w = word.load()
            if (count(w) > taken || w and (ENDED or CLOSED) != 0L) {
                // It came first: take the wait back, unless a wake already has it and resumes us.
                if (waiter.compareAndSet(resumable, Idle)) Unit else COROUTINE_SUSPENDED
            } else {
                COROUTINE_SUSPENDED
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private fun take(): Kept {
        if (headAt == SEGMENT) {
            val used = head
            // The producer linked the next segment before it published the count that brought us here.
            head = used.next as Segment
            headAt = 0
            used.next = ChainEnd
            spare.compareAndSet(ChainEnd, used).let { }
        }
        val piece = head.items[headAt]
        head.items[headAt] = NoPiece
        headAt++
        taken++
        return piece
    }

    private fun takeSpare(): Segment =
        when (val s = spare.exchange(ChainEnd)) {
            is Segment -> s
            ChainEnd -> Segment()
        }

    override fun toString(): String = "BodyStream(${word.load()}, taken=$taken)"

    private companion object {
        const val FLAG_BITS = 2
        const val ENDED = 1L
        const val CLOSED = 2L
        const val ONE = 1L shl FLAG_BITS
        const val SEGMENT = SEGMENT_SIZE

        fun count(w: Long): Long = w ushr FLAG_BITS
    }
}

/** A link of a [BodyStream]'s chain of segments: a segment, or the end of the chain. */
private sealed interface Chain

private object ChainEnd : Chain

/** A run of queued pieces; [next] is written by the producer before the count that reaches it is published. */
private class Segment : Chain {
    val items = Array<Kept>(SEGMENT_SIZE) { NoPiece }
    var next: Chain = ChainEnd
}

private const val SEGMENT_SIZE = 16

/** No caller waits. */
private object Idle : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** An empty place in a segment. */
private object NoPiece : Kept {
    override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    override fun release() = Unit
}
