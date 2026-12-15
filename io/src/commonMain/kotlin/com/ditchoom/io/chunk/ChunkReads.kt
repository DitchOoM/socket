package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/** What a link's scoped reads take their bytes from: one caller at a time. */
@InternalIoApi
interface ChunkReads {
    /**
     * The next bytes without waiting: a [ReadBuffer] of them, the [Throwable] the link's read ended with, or [NotNow],
     * after which [next] is called. As one reference, not a sealed result, so a read that finds bytes allocates nothing.
     */
    fun now(): Any = NotNow

    /**
     * The next bytes, waiting at most [deadline]; throws as the link's reads do. The answer is an `Outcome<ReadBuffer>`
     * erased with [erased]: a [ReadBuffer] or the [Failure]. A suspend function that returns an inline class is never a
     * tail call, so its caller kept a continuation of its own for every wait; a plain reference is one.
     */
    suspend fun next(deadline: Duration): Any

    /** After [next] was cancelled: the bytes it had got by then, once; empty when none. */
    fun late(): ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /**
     * The reader's, just before a [next] that waits for a frame: [ask] (null when the wait is for something else, or ends) may be
     * offered the bytes by the thread that reads them, which decodes a small whole frame there; see [LoopFrameAsk]. A source
     * with no thread of its own to decode on ignores it.
     */
    fun placing(ask: LoopFrameAsk?) {}

    /** Whether [placing] does anything: a link whose receives are never offered a frame makes no ask. */
    val placesFrames: Boolean get() = false

    /** A buffer [now], [next] or [late] answered is done with. Called once for each. */
    fun giveBack(bytes: ReadBuffer) = bytes.freeIfNeeded()
}

/** An `Outcome<ReadBuffer>` as [ChunkReads.next] answers it: the [ReadBuffer], or the [Failure], with nothing boxed. */
@InternalIoApi
@Suppress("NOTHING_TO_INLINE") // inlined so the Outcome is never boxed
inline fun Outcome<ReadBuffer>.erased(): Any = fold({ it }, { it })

/** What [ChunkReads.next] answered, as the `Outcome<ReadBuffer>` it erases. */
@InternalIoApi
fun outcomeOf(answer: Any): Outcome<ReadBuffer> =
    when (answer) {
        is ReadBuffer -> Outcome.ok(answer)
        is Failure -> Outcome.failed(answer)
        else -> error("a chunk read answers a buffer or a failure, not $answer")
    }

/** A read or a send cannot finish without waiting. */
@InternalIoApi
object NotNow

/**
 * The bytes a link's owned read ([read]) answers, freed once read. A link whose transport completes a read on a thread of its own
 * (the ring's poller, Network.framework's queue) sets [arrivals] and calls [arrived] there, with the bytes, before it resumes the
 * reader: a parked receive's ask decodes a small whole frame on that thread, in the pass that read it.
 */
@InternalIoApi
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
class OwnedChunks(
    private val read: suspend (Duration) -> Outcome<ReadBuffer>,
    private val arrivals: Boolean = false,
) : ChunkReads {
    private val asking = kotlin.concurrent.atomics.AtomicReference<AskedFrames>(NoFrameAsked)

    override val placesFrames: Boolean get() = arrivals

    override fun placing(ask: LoopFrameAsk?) {
        asking.store(if (ask == null) NoFrameAsked else AskedFrames.Wanted(ask))
    }

    /** The thread that completed a read: [bytes] hold the read's, from their position. Offers them to the receive parked on them. */
    fun arrived(bytes: ReadBuffer) {
        when (val wanted = asking.load()) {
            is AskedFrames.Wanted -> wanted.ask.offer(bytes)
            NoFrameAsked -> Unit
        }
    }

    /** As [arrived], for a buffer the transport filled to [received] bytes and has not yet flipped for reading. */
    fun arrivedIn(
        bytes: ReadBuffer,
        received: Int,
    ) {
        if (asking.load() !is AskedFrames.Wanted) return
        val position = bytes.position()
        val limit = bytes.limit()
        bytes.setLimit(position + received)
        try {
            arrived(bytes)
        } finally {
            bytes.setLimit(limit)
            bytes.position(position)
        }
    }

    override suspend fun next(deadline: Duration): Any = read(deadline).erased()
}

/** Whether a receive is parked on a link's [OwnedChunks] and asked to have its frame decoded where the bytes arrive. */
private sealed interface AskedFrames {
    class Wanted(
        val ask: LoopFrameAsk,
    ) : AskedFrames
}

private object NoFrameAsked : AskedFrames
