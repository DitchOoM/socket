@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpId
import kotlinx.coroutines.DisposableHandle
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.hours

/**
 * The real [ReadHoldCell] over a buffer of numbered bytes and no connection. The loop holds bytes, lends them to a
 * block, and ends the connection; a read after the end is lent what is kept, and its block takes some and keeps the
 * rest; the caller stops the stream. It counts what a reader must never meet: a byte seen twice, a byte seen after the
 * buffer went back, the end answered while bytes it never showed were kept, the buffer given back twice. [unread] is
 * the stream's place among the end's unread streams. [between] runs once, at the moment the end has published that
 * the buffer keeps bytes and has not yet told the connection. A block may grow the buffer before it returns, as a
 * receive does for a frame: the buffer it had goes back at once and [storage] names the one that replaces it.
 *
 * The bytes are in pool memory until the ended connection puts them to rest ([memory]). Once the connection ended, work it refuses runs on the thread
 * that handed it over, so a stop on another thread meets the end there too ([toLoop]).
 */
internal class HoldModel(
    /** The control: a last read's return that only hands the buffer back, neither freeing one that keeps nothing nor settling. */
    private val forgetsLast: Boolean = false,
) : ReadHoldCell() {
    private var from = 0
    private var until = 0
    private val total = AtomicInt(0)
    private val seen = AtomicInt(0)
    private val seenBits = AtomicInt(0)
    private val blockHas = AtomicInt(0)
    private val endPublished = AtomicInt(0)
    private val stopped = AtomicInt(0)
    val unread = AtomicInt(0)
    val freed = AtomicInt(0)
    val seenTwice = AtomicInt(0)
    val seenAfterFree = AtomicInt(0)
    val endBeforeBytes = AtomicInt(0)
    val grewAfterFree = AtomicInt(0)
    val freedStale = AtomicInt(0)

    /** Where the bytes are. Plain, as the real buffer's fields are: whoever has the buffer reads and writes it. */
    private enum class Memory { Pool, Rest, Gone }

    private var memory = Memory.Pool

    /** How often the pool's buffer went back, and how often its bytes were read once it had. */
    val poolBacks = AtomicInt(0)
    val readAfterPoolBack = AtomicInt(0)

    /** A read waits for the bytes to rest. */
    private val readWaits = AtomicInt(0)

    /** Whether a read that waited for the bytes to rest was never answered. */
    fun leftWaiting(): Boolean = readWaits.load() == 1 && now() !is ReadHold.BeingRested

    /** How often a read was told that another one is under way while the ended connection's bytes were put to rest, and none was. */
    val busyForNothing = AtomicInt(0)

    /** Which buffer the bytes are in: written by the block that has it, read by whoever gives it back. */
    private var storage = 0
    var between: () -> Unit = {}

    /** The loop, before the end, with nobody waiting: the buffer holds [count] bytes for the next read. Once: the bytes are numbered from the first. */
    fun holds(count: Int) {
        if (total.load() == 0 && endPublished.load() == 0 && now() is ReadHold.Idle) {
            from = 0
            until = count
            total.store(count)
        }
    }

    private val epochs = AtomicInt(0)
    private val settlePending = AtomicInt(0)
    private val lastReturned = AtomicInt(0)
    private val ranAfterLast = AtomicInt(0)

    /** The loop lends what is kept, with the stream's end, to a read's block that keeps it. */
    fun lendsLastToBlock() {
        if (keptCount() > 0 && moved(ReadHold.Idle, LAST)) {
            blockHas.store(1)
            lastReturned.store(1)
        }
    }

    /** After a last read returned and the loop ran, a buffer that keeps nothing was not given back, though the stream is not stopped. */
    fun neverFreed(): Boolean {
        val given = freed.load() > 0
        return ranAfterLast.load() == 1 && stopped.load() == 0 && !given && keptCount() == 0 && now() is ReadHold.Idle
    }

    /** The loop lends what is kept to a read's block. */
    fun lendsToBlock() {
        if (keptCount() > 0 && moved(ReadHold.Idle, ReadHold.Lent)) blockHas.store(1)
    }

    /** A read parks for [need] bytes as [caller]: the loop has the buffer and owes it an answer. */
    fun waits(
        caller: Continuation<ReadNext>,
        need: Int,
    ) {
        moved(ReadHold.Idle, PlainWaiting(caller, 1.hours, OpId(1), ReadWant.frame(need), 0, DisposableHandle {}))
    }

    /** The loop wakes the parked read with what is kept and the stream's end, which it read with them. */
    fun lendsLastTo(waiting: ReadHold.Waiting): Landed {
        val landed = woken(waiting, LAST, LENT)
        if (landed == Landed.First) blockHas.store(1)
        return landed
    }

    /** The block the loop lent to takes [take] bytes, keeps the rest, and returns. */
    fun blockReturns(take: Int) {
        if (blockHas.load() == 0) return
        takes(take)
        blockHas.store(0)
        blockReturned()
    }

    private fun blockReturned() {
        if (forgetsLast && moved(LAST, ReadHold.Idle)) return
        returned()
    }

    /** How many bytes blocks took. */
    fun seenCount(): Int = seen.load()

    /** How many bytes the stream still keeps. */
    fun kept(): Int = keptCount()

    /** A block has the bytes the loop lent and has not returned. */
    fun blockOut(): Boolean = blockHas.load() == 1

    /** The caller of the read the loop lent bytes to was cancelled before its block ran: the block never runs, the bytes stay. */
    fun cancelledAfterLend() {
        if (blockHas.compareAndSet(1, 0)) cancelledAfter(LENT)
    }

    /** The control: the same caller drops the bytes it was lent, as a cancellation that forgot to give them back would. */
    fun dropsTheLentBytes() {
        blockHas.compareAndSet(1, 0)
    }

    /** Bytes the loop lent were seen more than once. */
    fun sawAByteTwice(): Boolean = seenTwice.load() > 0

    /** How often the loop was handed the buffer, and how often the stream was settled from the thread the read was made on. */
    val handedToLoop = AtomicInt(0)
    val settled = AtomicInt(0)

    /** The block the loop lent to takes [take] bytes, moves the rest into a larger buffer, and returns. */
    fun blockGrowsAndReturns(take: Int) {
        if (blockHas.load() == 0) return
        takes(take)
        if (freed.load() > 0) grewAfterFree.incrementAndFetch()
        storage += 1
        blockHas.store(0)
        blockReturned()
    }

    /** A read that needs [need] bytes, made when the buffer is not the loop's; its block takes them and keeps the rest. */
    fun read(need: Int): ReadNext {
        if (blockHas.load() == 1 || receiverHasIt.load() == 1) return ReadNext.Busy
        // Before the end the loop has the buffer: a read of the model does not park there ([waits] does).
        if (now() is ReadHold.Idle) return ReadNext.Busy
        // As a read parks: the bytes being put to rest are waited for, and whoever rests them answers.
        // Its caller is suspended until then, so it makes no other read.
        if (!readWaits.compareAndSet(0, 1)) return ReadNext.Busy
        val waiting = PlainWaiting(Reader(need), 1.hours, OpId(1), ReadWant.frame(need), REST_WAIT, DisposableHandle {})
        if (waitsForRest(waiting)) return UNMET
        readWaits.store(0)
        val next = notIdle(need)
        if (next === ReadNext.Busy && now() is ReadHold.BeingRested) busyForNothing.incrementAndFetch()
        if (next === LENT) {
            takes(need)
            returned()
        }
        return next
    }

    /** The caller of a read that waited for the bytes to rest: its block takes what it needs when it is answered with them. */
    private inner class Reader(
        private val need: Int,
    ) : Continuation<ReadNext> {
        override val context: CoroutineContext = EmptyCoroutineContext

        override fun resumeWith(result: Result<ReadNext>) {
            if (result.getOrNull() === LENT) {
                takes(need)
                returned()
            }
            readWaits.store(0)
        }
    }

    /** The receiver's work, handed to the loop: it asks for what the reads kept there, or where the ended connection refuses it. */
    private val receiverAsks = AtomicInt(0)

    /** The stream refuses reads from here: its receiver has it. */
    private val receiverHasIt = AtomicInt(0)

    /** The app gives the stream a receiver, which takes over what the reads kept. */
    fun receiverComes() {
        if (blockHas.load() == 1 || passOn() == Pass.InRead) return
        receiverHasIt.store(1)
        receiverAsks.store(1)
        if (endPublished.load() == 1) receiverWorks()
    }

    private fun receiverWorks() {
        if (receiverAsks.compareAndSet(1, 0)) asks()
    }

    /** It asks again when it is told that the bytes rest just now. */
    private fun asks() {
        when (passedTo { asks() }) {
            PassedOn.Taken -> {
                takes(keptCount())
                giveBack()
                unread.store(0)
            }
            PassedOn.Later, PassedOn.LetGo -> Unit
        }
    }

    /** The connection ends: published first, then each stream's buffer is told. */
    fun end() {
        endPublished.store(1)
        receiverWorks()
        connectionEnded()
    }

    /** The caller stops the stream, and the stream leaves the unread ones. */
    fun stop() {
        stopped.store(1)
        letGo()
        unread.store(0)
    }

    /** The loop runs a move the stream asked of it. */
    fun runs() {
        receiverWorks()
        if (now() is ReadHold.Leaving) leave()
        if (settlePending.compareAndSet(1, 0)) spent(ReadEnd.Ended(END))
        if (lastReturned.load() == 1 && blockHas.load() == 0) ranAfterLast.store(1)
    }

    /** No block out, nothing stopped: every byte held was seen or is still kept. */
    fun lost(): Boolean {
        if (blockHas.load() == 1 || stopped.load() == 1) return false
        val kept = if (now() is ReadHold.Left) 0 else keptCount()
        return seen.load() + kept != total.load()
    }

    /** After the end, no block out, nothing stopped: the stream is unread exactly while its buffer keeps bytes. */
    fun unreadWrong(): Boolean {
        if (endPublished.load() == 0 || blockHas.load() == 1 || stopped.load() == 1) return false
        return (unread.load() == 1) != (now() is ReadHold.EndedKept)
    }

    private fun takes(count: Int) {
        val upTo = minOf(from + count, until)
        for (byte in from until upTo) {
            if (freed.load() > 0) seenAfterFree.incrementAndFetch()
            readsMemory()
            val bit = 1 shl byte
            // One reader at a time: a read and a block's return are never made at once.
            val was = seenBits.load()
            if ((was and bit) != 0) seenTwice.incrementAndFetch()
            seenBits.store(was or bit)
            seen.incrementAndFetch()
        }
        from = upTo
    }

    override fun keptCount(): Int = until - from

    override fun showsKept(need: Int): ReadNext = LENT

    override fun rests() {
        repeat(until - from) { readsMemory() }
        val was = memory
        memory = Memory.Rest
        if (was == Memory.Pool) poolBacks.incrementAndFetch()
    }

    private fun readsMemory() {
        if (memory == Memory.Gone || memory == Memory.Pool && poolBacks.load() > 0) readAfterPoolBack.incrementAndFetch()
    }

    override fun heldBack(bytes: ReadBuffer) = bytes.freeIfNeeded()

    override fun giveBack() {
        given = storage
        freed.incrementAndFetch()
        val was = memory
        memory = Memory.Gone
        if (was == Memory.Pool) poolBacks.incrementAndFetch()
    }

    /** The buffer [giveBack] gave back: a later growth would have replaced one already gone. */
    private var given = NOT_GIVEN

    /** Whether the buffer given back was not the last one a block grew into. */
    fun gaveBackStale(): Boolean = freed.load() > 0 && given != storage

    override fun keptAtEnd() {
        val now = between
        between = {}
        now()
        unread.store(1)
    }

    override fun readReturned() {
        if (endPublished.load() == 1) unread.store(0)
    }

    override fun settle() {
        settled.incrementAndFetch()
        settlePending.store(1)
    }

    override fun toLoop() {
        handedToLoop.incrementAndFetch()
        if (endPublished.load() == 1) connectionEnded()
    }

    override fun afterEnd(need: Int): ReadNext {
        if (stopped.load() == 0 && seen.load() < total.load()) endBeforeBytes.incrementAndFetch()
        return END
    }

    override fun unmetAfterEnd(): ReadNext = UNMET

    override fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        decoded: LoopAnswer,
    ): Landed =
        if (moved(waiting, to)) {
            // As the real lend does: after the move that won, before the read is resumed.
            waiting.question.published(decoded, tagOf(waiting.question), QuicFrameFailure.Unframed)
            if (decoded == LoopAnswer.Decoded) lentDecoded.store(lentDecoded.load() or (1 shl tagOf(waiting.question)))
            waiting.answered(next)
            Landed.First
        } else {
            Landed.Late
        }

    override fun wokenAtEnd(waiting: ReadHold.Waiting): Landed =
        if (ended(waiting) == AtEnd.Moved) {
            Landed.Late
        } else {
            waiting.answered(UNMET)
            Landed.First
        }

    /**
     * A read parks as a caller that counts its resumes and the releases of its watch; false when the buffer was not
     * the loop's to hold a read.
     */
    fun parks(
        need: Int,
        question: Question = NoQuestion,
    ): ParkedRead {
        val caller = CountingCaller()
        val waiting = waitingFor(caller, 1.hours, OpId(1), ReadWant.frame(need), epochs.incrementAndFetch(), caller, question)
        lastQuestion = question
        return ParkedRead(waiting, caller, moved(ReadHold.Idle, waiting))
    }

    /** The question of the read most recently made: what the stream's shared ask held before a read carried its own. */
    private var lastQuestion: Question = NoQuestion

    /** Which frame tags ([TagDecoder]) the loop lent a read with, as a bit each. */
    val lentDecoded = AtomicInt(0)

    /** How often the loop decoded a frame, for a read that was still waiting or not. */
    val decodes = AtomicInt(0)

    private fun tagOf(question: Question): Int =
        when (question) {
            is FrameQuestion -> (question.decoder as TagDecoder).tag
            is NoQuestion -> 0
        }

    /**
     * The loop's pass over the read that waits, as [ReadInbox]'s drain makes it when the read is a receive: it decodes the frame
     * for the read it looked at, then lends it the kept bytes. [between] runs after the decode and before the lend, where another
     * thread may cancel the read and park the next. [onSharedAsk] is the control: the decode is made with, and written to, the ask
     * the stream's latest read armed, as it was before a read carried its question, so the read parked since gets the answer.
     */
    fun drainsDecoding(
        onSharedAsk: Boolean = false,
        between: () -> Unit = {},
    ): Landed {
        val waiting =
            when (val now = now()) {
                is ReadHold.Waiting -> now
                else -> return Landed.Late
            }
        if (keptCount() < waiting.want.need) return Landed.Late
        var decoded = LoopAnswer.None
        if (onSharedAsk) {
            val armed = lastQuestion
            if (armed is FrameQuestion) {
                decodes.incrementAndFetch()
                between()
                armed.ask.decoded(tagOf(armed))
            } else {
                between()
            }
        } else {
            if (waiting.question is FrameQuestion) {
                decodes.incrementAndFetch()
                decoded = LoopAnswer.Decoded
            }
            between()
        }
        val landed = woken(waiting, ReadHold.Lent, LENT, decoded)
        if (landed == Landed.First) blockHas.store(1)
        return landed
    }

    /** The loop answers the read that waits, if one does, with the bytes it lends; a block has them until it returns. */
    fun answersWaiting(): Landed {
        val now = now()
        if (now !is ReadHold.Waiting) return Landed.Late
        val landed = woken(now, ReadHold.Lent, LENT)
        if (landed == Landed.First) blockHas.store(1)
        return landed
    }

    /**
     * The loop's pass over the read that waits, as [ReadInbox]'s drain makes it, after the stream's end: it looks at the
     * read, lends it what is kept when that is all it needs, and otherwise answers it that the stream ends short of it.
     * [between] runs after the look and before the answer, where another thread may cancel the read and park the next.
     * [looksAgain] is the control: the answer goes to whichever read waits when it is given, as it did before the answer
     * named its read, so a read parked since is answered for the need of the one cancelled.
     */
    fun drains(
        looksAgain: Boolean = false,
        between: () -> Unit = {},
    ): Landed {
        val waiting =
            when (val now = now()) {
                is ReadHold.Waiting -> now
                else -> return Landed.Late
            }
        if (keptCount() >= waiting.want.need) {
            between()
            val landed = woken(waiting, ReadHold.Lent, LENT)
            if (landed == Landed.First) blockHas.store(1)
            return landed
        }
        between()
        if (!looksAgain) return answer(waiting, UNMET)
        return when (val again = now()) {
            is ReadHold.Waiting -> answer(again, UNMET)
            else -> Landed.Late
        }
    }

    /** A parked read's caller: it counts how often it was resumed, and how often its watch was let go. */
    class CountingCaller :
        Continuation<ReadNext>,
        DisposableHandle {
        val resumed = AtomicInt(0)
        val let = AtomicInt(0)
        val cancelled = AtomicInt(0)
        val short = AtomicInt(0)

        override val context: CoroutineContext = EmptyCoroutineContext

        override fun resumeWith(result: Result<ReadNext>) {
            resumed.incrementAndFetch()
            if (result.getOrNull() is ReadNext.Cancelled) cancelled.incrementAndFetch()
            if (result.getOrNull() is ReadNext.Unmet) short.incrementAndFetch()
        }

        override fun dispose() {
            let.incrementAndFetch()
        }
    }

    /** A read that parked ([published] says whether the buffer took it), with the caller that waits in it. */
    class ParkedRead(
        val waiting: ReadHold.Waiting,
        val caller: CountingCaller,
        val published: Boolean,
    )

    companion object {
        private const val NOT_GIVEN = -1

        /** The number of a read that waits for the bytes to rest. */
        const val REST_WAIT = 1_000
        val LENT = ReadNext.Lent(BufferFactory.Default.allocate(1.bytes))
        val END = ReadNext.Ended(ScopedRead.End.PeerFinished)
        val UNMET = ReadNext.Unmet(ScopedRead.End.PeerFinished)
        val LAST = ReadEnd.Ended(END).lentLast
    }
}

/** A decoder that makes its [tag] of any frame: which read's question decoded a frame is read off the value. */
internal class TagDecoder(
    val tag: Int,
) : Decoder<Int> {
    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Int = tag
}

/** A framing no model reads: a question needs one. */
internal object ModelFraming : FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = FrameSize.NeedsMoreData
}
