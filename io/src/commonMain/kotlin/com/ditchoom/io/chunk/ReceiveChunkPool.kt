@file:OptIn(ExperimentalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.CreditedRun
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicIntArray
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Where a [ReceiveChunkPool] gets its chunks' memory and gives it back. One allocate, one free per chunk, ever. */
internal interface ChunkMemory {
    fun allocate(size: Int): PlatformBuffer

    fun free(buffer: PlatformBuffer)
}

/**
 * [ChunkMemory] from a [BufferFactory]; a chunk is freed with [PlatformBuffer.freeNativeMemory]. A factory that answers more
 * than was asked (a pool of 64 KiB runs, for a 4 KiB chunk) has its buffer cut into as many chunks as it holds, because the lane reads into
 * a chunk's whole capacity and the pool's bound on held bytes is `capacity * chunkSize`; the last of them freed gives the buffer back.
 */
internal class FactoryChunkMemory(
    private val factory: BufferFactory,
) : ChunkMemory {
    private val cutting = AtomicReference<Cutting>(Cutting.Nothing)

    override fun allocate(size: Int): PlatformBuffer {
        val now = cutting.load()
        if (now is CutRun && now.size == size) {
            val at = now.next()
            if (at >= 0) return Cut(now, at)
        }
        val whole = factory.allocate(size.bytes)
        if (whole.capacity == size) return whole
        val run = CutRun(whole, size)
        cutting.store(run)
        return Cut(run, 0)
    }

    override fun free(buffer: PlatformBuffer) = buffer.freeNativeMemory()

    private sealed interface Cutting {
        data object Nothing : Cutting
    }

    /** [whole] in chunks of [size] bytes, made with the first of them cut and held by it. Any thread. */
    private class CutRun(
        val whole: PlatformBuffer,
        val size: Int,
    ) : Cutting {
        private val holders = AtomicInt(1)
        private val cut = AtomicInt(1)

        /** Where the next chunk begins, held for it; [NONE] when all are cut, or the run went back. */
        fun next(): Int {
            while (true) {
                val now = holders.load()
                if (now == 0) return NONE
                if (holders.compareAndSet(now, now + 1)) break
            }
            val at = cut.fetchAndAdd(1).toLong() * size
            if (at + size <= whole.capacity) return at.toInt()
            letGo()
            return NONE
        }

        fun letGo() {
            if (holders.decrementAndFetch() == 0) whole.freeNativeMemory()
        }
    }

    /** The chunk of [run] that begins at [at]. */
    @OptIn(InternalBufferApi::class)
    private class Cut(
        private val run: CutRun,
        at: Int,
        private val view: PlatformBuffer = run.whole.slice(at, run.size, run.whole.byteOrder),
    ) : PlatformBuffer by view,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = view

        // The view holds a share of a pooled run of its own: both go back, or the run never does.
        override fun freeNativeMemory() {
            try {
                view.freeNativeMemory()
            } finally {
                run.letGo()
            }
        }
    }

    private companion object {
        const val NONE = -1
    }
}

/** A chunk released more often than it was held, or a [Kept] released twice: the holder's bug, never the pool's. */
internal class ReleasedTwice(
    val chunk: Int,
) : IllegalStateException()

/** A holder added to a chunk nobody holds any more (it may already be lent to someone else). */
internal class HeldAfterRelease(
    val chunk: Int,
) : IllegalStateException()

/**
 * Fixed-size receive chunks: a link reads into one, lends it to its machine, and the chunk comes back when its last
 * holder lets go. At most [capacity] chunks ever exist, so the memory it retains is bounded by
 * `capacity * chunkSize`; a chunk is allocated the first time the pool has none free, then reused.
 *
 * Lock-free and allocation-free once warm: the free chunks are a stack of indices whose head carries a tag, so a
 * pop that raced a pop-and-push of the same chunk fails its compare-and-set (no ABA). [close] swaps the head for
 * `CLOSED` in one step: the chunks it took are freed by it, and a chunk lent at that moment is freed by whoever
 * releases it last, whose push finds the head closed. A chunk is therefore freed exactly once, and never while lent.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReceiveChunkPool(
    val chunkSize: Int,
    val capacity: Int,
    private val memory: ChunkMemory,
    /** Runs on the releasing thread each time a chunk comes back to the stack: how a link starved of chunks wakes. */
    private val recycled: () -> Unit = {},
) {
    init {
        require(chunkSize > 0) { "chunkSize must be positive, was $chunkSize" }
        require(capacity in 1..MAX_CAPACITY) { "capacity must be in 1..$MAX_CAPACITY, was $capacity" }
    }

    /** `tag shl 32 or (index + 1)`, `0` low bits for empty, or [CLOSED]. */
    private val head = AtomicLong(0L)

    /** `index + 1` of the chunk below each free chunk, `0` at the bottom. Written before the push that publishes it. */
    private val segments = AtomicArray<Segment?>(arrayOfNulls<Segment>((capacity + SEGMENT - 1) / SEGMENT))

    /** The [SEGMENT] chunks' links and objects around [index], made with the first chunk made there: a pool of a thousand holds a few. */
    private class Segment {
        val below = AtomicIntArray(SEGMENT)
        val chunks = arrayOfNulls<ReceiveChunk>(SEGMENT)
    }

    private fun segment(index: Int): Segment {
        val at = index / SEGMENT
        val seen = segments.loadAt(at)
        if (seen != null) return seen
        // Expects what was read, not a literal null: Kotlin/JS's fresh array slots are not `null` to a compare-and-set.
        segments.compareAndSetAt(at, seen, Segment())
        return segments.loadAt(at)!!
    }

    private fun belowOf(index: Int): Int = segment(index).below.loadAt(index % SEGMENT)

    private fun chunkOf(index: Int): ReceiveChunk = segment(index).chunks[index % SEGMENT]!!

    private val created = AtomicInt(0)

    /** Chunks alive (created and not freed): what the pool retains. */
    val alive: Int get() = created.load() - freed.load()

    private val freed = AtomicInt(0)

    /** Chunks lent and not yet back on the stack: zero means every chunk is home, so [trim] may give their memory back. */
    private val lent = AtomicInt(0)

    /** Whether a chunk can be lent now: one is free, or fewer than [capacity] exist. Only grows until the lane lends one. */
    fun canLend(): Boolean {
        val h = head.load()
        return h != CLOSED && ((h and LOW) != 0L || created.load() < capacity)
    }

    /** Whether every chunk is back on the stack. */
    val allHome: Boolean get() = lent.load() == 0

    /**
     * Lends a chunk with one holder: [lent] with it, [exhausted] when all [capacity] chunks are out, [closed] after
     * [close]. The chunk's buffer is cleared for writing.
     */
    inline fun <R> acquire(
        lent: (ReceiveChunk) -> R,
        exhausted: () -> R,
        closed: () -> R,
    ): R {
        val taken = take()
        return when {
            taken >= 0 -> lent(chunkAt(taken))
            taken == TAKE_EXHAUSTED -> exhausted()
            else -> closed()
        }
    }

    /** An index lent with one holder, or [TAKE_EXHAUSTED] / [TAKE_CLOSED]. */
    @PublishedApi
    internal fun take(): Int {
        while (true) {
            val h = head.load()
            if (h == CLOSED) return TAKE_CLOSED
            val top = (h and LOW).toInt()
            if (top == 0) return create()
            val index = top - 1
            val next = (h and TAG) + TAG_ONE or belowOf(index).toLong()
            if (head.compareAndSet(h, next)) {
                lent.incrementAndFetch()
                chunkOf(index).lend()
                return index
            }
        }
    }

    private fun create(): Int {
        while (true) {
            val n = created.load()
            if (n == capacity) {
                // A release may have pushed one since the pop saw an empty stack.
                return if (head.load() and LOW != 0L) take() else TAKE_EXHAUSTED
            }
            if (created.compareAndSet(n, n + 1)) {
                val chunk = ReceiveChunk(this, n, allocateMemory())
                segment(n).chunks[n % SEGMENT] = chunk
                lent.incrementAndFetch()
                chunk.lend()
                return n
            }
        }
    }

    @PublishedApi
    internal fun chunkAt(index: Int): ReceiveChunk = chunkOf(index)

    /** The last holder of [chunk] let go: back on the stack, or freed if the pool closed. */
    internal fun recycle(chunk: ReceiveChunk) {
        val index = chunk.index
        lent.decrementAndFetch()
        while (true) {
            val h = head.load()
            if (h == CLOSED) {
                free(chunk)
                return
            }
            segment(index).below.storeAt(index % SEGMENT, (h and LOW).toInt())
            if (head.compareAndSet(h, (h and TAG) + TAG_ONE or (index + 1).toLong())) {
                recycled()
                return
            }
        }
    }

    /** Frees every free chunk now and every lent one at its last release. Further acquires answer closed. Idempotent. */
    fun close() {
        val h = head.exchange(CLOSED)
        if (h == CLOSED) return
        var top = (h and LOW).toInt()
        while (top != 0) {
            val index = top - 1
            top = belowOf(index)
            free(chunkOf(index))
        }
    }

    private fun free(chunk: ReceiveChunk) {
        chunk.markFreed()
        chunk.freeSpareViews()
        chunk.freeMemoryWithChunk()
        freed.incrementAndFetch()
    }

    /**
     * Gives the memory of every chunk on the stack back to its factory; the chunks stay, and the next [acquire] of one allocates its
     * memory again. Only the lane may call it (the one that acquires), and only when [allHome]: nothing lends or pushes under it.
     */
    fun trim() {
        var top = (head.load() and LOW).toInt()
        while (top != 0) {
            val index = top - 1
            top = belowOf(index)
            chunkOf(index).giveBack()
        }
    }

    /** Chunks that hold memory now (lent ones and the untrimmed ones on the stack): zero once [trim] has given it all back. */
    val resident: Int get() = residentCount.load()

    private val residentCount = AtomicInt(0)

    internal fun freeMemory(buffer: PlatformBuffer) {
        residentCount.decrementAndFetch()
        memory.free(buffer)
    }

    internal fun allocateMemory(): PlatformBuffer {
        residentCount.incrementAndFetch()
        return memory.allocate(chunkSize)
    }

    @PublishedApi
    internal companion object {
        const val MAX_CAPACITY = (1 shl 30)

        private const val SEGMENT = 32
        const val TAKE_EXHAUSTED = -1
        const val TAKE_CLOSED = -2
        private const val CLOSED = -1L
        private const val LOW = 0xFFFF_FFFFL
        private const val TAG = LOW shl 32
        private const val TAG_ONE = 1L shl 32
    }
}

/**
 * One fixed-size chunk of a [ReceiveChunkPool]: its [buffer] and how many hold it. The link holds it while reading
 * into it and lending it; each [keep] adds a holder until that [Kept] is released. The last release returns it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReceiveChunk internal constructor(
    private val pool: ReceiveChunkPool,
    internal val index: Int,
    buffer: PlatformBuffer,
) {
    /** The chunk's memory: given back while the pool is trimmed, made again when the chunk is next lent. */
    private var memory: ChunkHold = ChunkHold.Taken(buffer)

    private sealed interface ChunkHold {
        class Taken(
            val buffer: PlatformBuffer,
        ) : ChunkHold

        data object Given : ChunkHold
    }

    /** The chunk's memory. Only while it is lent or on the stack untrimmed: the pool never reads it otherwise. */
    val buffer: PlatformBuffer
        get() =
            when (val now = memory) {
                is ChunkHold.Taken -> now.buffer
                ChunkHold.Given -> throw HeldAfterRelease(index)
            }

    /** Gives the memory back to [pool]'s factory. Only the lane, with every chunk home. */
    internal fun giveBack() {
        when (val now = memory) {
            is ChunkHold.Taken -> {
                freeSpareViews()
                pool.freeMemory(now.buffer)
                memory = ChunkHold.Given
            }
            ChunkHold.Given -> Unit
        }
    }

    /** Frees the memory with the chunk, if it still has any. */
    internal fun freeMemoryWithChunk() {
        when (val now = memory) {
            is ChunkHold.Taken -> pool.freeMemory(now.buffer)
            ChunkHold.Given -> Unit
        }
    }

    /** Holders, or [FREED] once the pool freed the memory. */
    private val holders = AtomicInt(0)

    /** Released [KeptSlice]s ready for the next [keep]: pushed by any releasing thread, popped only by the lane. */
    private val spareSlices = AtomicReference<KeptSlice?>(null)

    internal fun lend() {
        holders.store(1)
        when (memory) {
            is ChunkHold.Taken -> Unit
            ChunkHold.Given -> memory = ChunkHold.Taken(pool.allocateMemory())
        }
        buffer.resetForWrite()
    }

    internal fun markFreed() = holders.store(FREED)

    /** Gives back the share of the buffer's run each spare slice's view holds. Only after [markFreed]: every slice is spare then. */
    internal fun freeSpareViews() {
        while (true) {
            val top = spareSlices.load() ?: return
            if (spareSlices.compareAndSet(top, top.nextSpare)) {
                top.nextSpare = null
                top.freeView()
            }
        }
    }

    /** Adds a holder. Only someone who holds the chunk may add one. */
    fun retain() {
        while (true) {
            val n = holders.load()
            if (n <= 0) throw HeldAfterRelease(index)
            if (holders.compareAndSet(n, n + 1)) return
        }
    }

    /** Drops a holder; the last one returns the chunk to its pool. */
    fun release() {
        while (true) {
            val n = holders.load()
            if (n <= 0) throw ReleasedTwice(index)
            if (holders.compareAndSet(n, n - 1)) {
                if (n == 1) pool.recycle(this)
                return
            }
        }
    }

    /**
     * Keeps the [length] bytes at [offset] of [buffer] as a [Kept] that holds this chunk until released. Called on the
     * lane, by whoever holds the chunk. Allocation-free once this chunk has had as many slices out at once before.
     */
    fun keep(
        offset: Int,
        length: Int,
    ): ByteSegments = keep(offset, length, Uncounted, NoWake)

    /** As [keep], and its release adds [length] to [credit] and, when that was empty, calls [wake]. */
    fun keep(
        offset: Int,
        length: Int,
        credit: Credit,
        wake: LaneWake,
    ): ByteSegments {
        retain()
        val slice = popSpare() ?: KeptSlice(this, wholeView())
        slice.open(offset, length, credit, wake)
        // One run over the slice: closing the segments frees the slice, which pays the credit and returns the chunk.
        return byteSegmentsOfChunk(slice)
    }

    /** Single consumer (the lane), so a pop cannot meet a node popped and pushed back under it. */
    private fun popSpare(): KeptSlice? {
        while (true) {
            val top = spareSlices.load() ?: return null
            if (spareSlices.compareAndSet(top, top.nextSpare)) {
                top.nextSpare = null
                return top
            }
        }
    }

    internal fun pushSpare(slice: KeptSlice) {
        while (true) {
            val top = spareSlices.load()
            slice.nextSpare = top
            if (spareSlices.compareAndSet(top, slice)) return
        }
    }

    /** A view over all of [buffer] sharing its memory, made with [buffer]'s position and limit put back. */
    private fun wholeView(): PlatformBuffer {
        val position = buffer.position()
        val limit = buffer.limit()
        buffer.position(0)
        buffer.setLimit(buffer.capacity)
        val view = buffer.slice()
        buffer.setLimit(limit)
        buffer.position(position)
        return view
    }

    private companion object {
        const val FREED = -1
    }
}

/**
 * The one run of the [ByteSegments] a [ReceiveChunk.keep] answers: part of the chunk, read in place. The segments free
 * it ([freeNativeMemory]) when they are closed or the reader has read past it; that is the release that pays the
 * credit and drops the chunk's holder. Pooled on its chunk, so a keep in steady state allocates nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class KeptSlice(
    private val chunk: ReceiveChunk,
    private val view: PlatformBuffer,
) : PlatformBuffer by view,
    BufferWrapper,
    CreditedRun {
    /** One more at every opening and at every release: odd while the slice is open, and never the same for two openings. */
    private val turn = AtomicInt(0)

    /** The chunk's own memory, at this slice's bytes: a link writes it as it is, with no copy to staging first. */
    override fun wrapped(): PlatformBuffer {
        checkOpen(turn.load())
        return view
    }

    private fun checkOpen(turn: Int) {
        if (turn and 1 == 0) throw HeldAfterRelease(chunk.index)
    }

    /** Refuses a view made in [turn] once that opening is over. */
    internal fun checkStill(turn: Int) {
        if (this.turn.load() != turn) throw HeldAfterRelease(chunk.index)
    }

    // A slice is a view of the piece's memory and holds nothing of its own; valid while the piece is held.
    override fun slice(byteOrder: ByteOrder): PlatformBuffer {
        val now = turn.load()
        checkOpen(now)
        return pieceView(this, now, storage().slice(byteOrder))
    }

    override fun slice(
        offset: Int,
        length: Int,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val now = turn.load()
        checkOpen(now)
        return pieceView(this, now, storage().slice(offset, length, byteOrder))
    }

    private fun storage(): PlatformBuffer =
        when (val memory = view.unwrapFully()) {
            is PlatformBuffer -> memory
            else -> view
        }

    // Set by the lane before the release that reads them can see the slice (its turn publishes them).
    private var length = 0
    private var credit: Credit = Uncounted
    private var wake: LaneWake = NoWake

    /** The next spare slice of [chunk]; meaningful only while this one is spare. */
    internal var nextSpare: KeptSlice? = null

    internal fun open(
        offset: Int,
        length: Int,
        credit: Credit,
        wake: LaneWake,
    ) {
        view.setLimit(offset + length)
        view.position(offset)
        this.length = length
        this.credit = credit
        this.wake = wake
        turn.store(turn.load() + 1)
    }

    override fun payCreditNow() {
        // The holder calls this before it releases the slice, itself or on a thread it handed the slice to: the release that follows
        // then reads Uncounted and pays nothing.
        val to = credit
        if (to === Uncounted) return
        credit = Uncounted
        to.released(length.bytes, wake)
    }

    override fun freeNativeMemory() = release()

    /** The view's own share of the chunk's run goes back; the slice is never opened again. */
    internal fun freeView() = view.freeNativeMemory()

    fun release() {
        val now = turn.load()
        if (now and 1 == 0 || !turn.compareAndSet(now, now + 1)) throw ReleasedTwice(chunk.index)
        // Read before the push: once spare, the lane may open this slice again for another flow.
        val bytes = length
        val to = credit
        val wakes = wake
        chunk.pushSpare(this)
        chunk.release()
        if (to !== Uncounted) to.released(bytes.bytes, wakes)
    }
}

/** The credit of a slice kept without one: never added to. */
private val Uncounted = Credit()

private val NoWake = LaneWake { }
