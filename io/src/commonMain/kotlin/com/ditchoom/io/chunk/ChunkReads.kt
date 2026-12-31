@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import kotlinx.coroutines.yield
import kotlin.time.Duration

/** What a link's scoped reads take their bytes from: one caller at a time. */
@InternalIoApi
interface ChunkReads {
    /**
     * The next bytes without waiting: a [ReadBuffer] of them, the [Throwable] the link's read ended with, or [NotNow],
     * after which [next] is called. As one reference, not a sealed result, so a read that finds bytes allocates nothing.
     * [NotNow] may also say that asking the link is not worth a call, since [next] is told of what comes.
     */
    fun now(): Any = NotNow

    /** [now], and the link itself is asked whatever a read would expect of it: for one who does not go on to [next]. */
    fun look(): Any = now()

    /**
     * The next bytes, waiting at most [deadline]; throws as the link's reads do. The answer is an `Outcome<ReadBuffer>`
     * erased with [erased]: a [ReadBuffer] or the [Failure]. A suspend function that returns an inline class is never a
     * tail call, so its caller kept a continuation of its own for every wait; a plain reference is one. It may answer [NotNow]
     * too: something may be there, and [now] is asked again.
     */
    suspend fun next(deadline: Duration): Any

    /**
     * Whether a read goes to [next] though [now] may have bytes: it answered so many times in a row at once that the others on the reader's
     * thread come first ([InlineRun]), and [next] lets them. For a source of which one read may take many pieces; the reads themselves are
     * counted above ([com.ditchoom.io.ScopedReads.turnDue]). A look that is no read asks [now] all the same.
     */
    fun owesTurn(): Boolean = false

    /** Lets the others on the caller's thread run. A tail call down to the yield: a read that begins with it allocates nothing for it. */
    suspend fun giveTurn() = yield()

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

    /**
     * The reader left and nothing this source answered is lent any more: what it took for the reader and has not answered yet goes back.
     * Called by whoever has the reading turn, and more than once.
     */
    fun left() {}

    /**
     * A buffer [now], [next] or [late] answered, kept by a reader past its block: its unread bytes as segments whose
     * close is [giveBack], from any thread; or null when this source's buffers cannot leave it (the reader then copies).
     * The default goes with the default [giveBack], a free that any thread may make; a source that overrides [giveBack]
     * overrides this too.
     */
    fun handOver(bytes: ReadBuffer): ByteSegments? = byteSegmentsOfRun(bytes, FreedOnClose)
}

/** An `Outcome<ReadBuffer>` as [ChunkReads.next] answers it: the [ReadBuffer], or the [Failure], with nothing boxed. */
@InternalIoApi
@Suppress("NOTHING_TO_INLINE") // inlined so the Outcome is never boxed
inline fun Outcome<ReadBuffer, TransferFailed>.erased(): Any = fold({ it }, { it })

/** What [ChunkReads.next] answered, as the `Outcome<ReadBuffer>` it erases. */
@InternalIoApi
fun outcomeOf(answer: Any): Outcome<ReadBuffer, TransferFailed> =
    when (answer) {
        is ReadBuffer -> Outcome.ok(answer)
        is Failure -> Outcome.failed(transferFailed(answer))
        else -> error("a chunk read answers a buffer or a failure, not $answer")
    }

/** A read or a send cannot finish without waiting. */
@InternalIoApi
object NotNow

/**
 * The bytes a link's owned read ([read]) answers, freed once read. A link whose transport completes a read on a thread of its own
 * (the ring's poller, Network.framework's queue) sets [arrivals] and calls [arrived] there, with the bytes, before it resumes the
 * reader: a parked receive's ask decodes a small whole frame on that thread, in the pass that read it. [release] takes a buffer
 * back when its reader is done with it, also one kept past a block, from any thread: a link whose buffers come from a pool it
 * closes with the link returns them to that pool's factory there.
 */
@InternalIoApi
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
class OwnedChunks(
    private val read: suspend (Duration) -> Outcome<ReadBuffer, TransferFailed>,
    private val arrivals: Boolean = false,
    private val release: (ReadBuffer) -> Unit = FREED,
) : ChunkReads {
    private val kept = if (release === FREED) FreedOnClose else RunRelease(release)

    // The ask itself, null when no receive is parked on frames: no wrapper is made for each wait, which a 64 KiB frame's chunks repeat.
    private val asking = kotlin.concurrent.atomics.AtomicReference<LoopFrameAsk?>(null)

    override val placesFrames: Boolean get() = arrivals

    override fun placing(ask: LoopFrameAsk?) {
        asking.store(ask)
    }

    /** The thread that completed a read: [bytes] hold the read's, from their position. Offers them to the receive parked on them. */
    fun arrived(bytes: ReadBuffer) {
        asking.load()?.offer(bytes)
    }

    /** As [arrived], for a buffer the transport filled to [received] bytes and has not yet flipped for reading. */
    fun arrivedIn(
        bytes: ReadBuffer,
        received: Int,
    ) {
        if (asking.load() == null) return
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

    override fun giveBack(bytes: ReadBuffer) = release(bytes)

    override fun handOver(bytes: ReadBuffer): ByteSegments? = byteSegmentsOfRun(bytes, kept)
}

private val FREED: (ReadBuffer) -> Unit = { it.freeIfNeeded() }

/** A handed-over buffer of a source whose give-back is a free: freed once, when its segments close. */
private val FreedOnClose = RunRelease { it.freeIfNeeded() }
