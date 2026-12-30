@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalBufferApi::class)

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
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.CreditedRun
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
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
            val at = now.run.next(size)
            if (at != SharedRun.NONE) return now.run.part(at, size)
        }
        val whole = factory.allocate(size.bytes)
        if (whole.capacity == size) return whole
        val run = SharedRun(whole, size)
        cutting.store(CutRun(run, size))
        return run.part(0, size)
    }

    override fun free(buffer: PlatformBuffer) = buffer.freeNativeMemory()

    private sealed interface Cutting {
        data object Nothing : Cutting
    }

    /** [run] in chunks of [size] bytes. */
    private class CutRun(
        val run: SharedRun,
        val size: Int,
    ) : Cutting
}

/** A chunk released more often than it was held, or what a [ReceiveChunk.keep] gave, released twice: the holder's bug, never the pool's. */
internal class ReleasedTwice(
    val chunk: Int,
) : IllegalStateException()

/** A holder added to a chunk nobody holds any more (it may already be lent to someone else). */
internal class HeldAfterRelease(
    val chunk: Int,
) : IllegalStateException()

/**
 * Fixed-size receive chunks: a link reads into one, lends it to its machine, and the chunk comes back when its last
 * holder lets go. At most [capacity] chunks are lent and not [taken over][takeOver], so the memory the link itself retains is bounded by
 * `capacity * chunkSize`; a chunk is allocated the first time the pool has none free, then reused.
 *
 * A reader that keeps a piece past its read takes the chunk over: it is the reader's from then on, and another may be lent in its place. So
 * a reader never waits for bytes that its own kept pieces keep out. At most [mostTaken] chunks are, since a small piece holds a whole one;
 * a reader that keeps more gets copies, which hold what they are.
 *
 * Lock-free and allocation-free once warm: the free chunks are a stack of indices whose head carries a tag, so a
 * pop that raced a pop-and-push of the same chunk fails its compare-and-set (no ABA). One thread at a time acquires. [close] swaps the head for
 * `CLOSED` in one step: the chunks it took are freed by it, and a chunk lent at that moment is freed by whoever
 * releases it last, whose push finds the head closed. A chunk is therefore freed exactly once, and never while lent.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReceiveChunkPool(
    val chunkSize: Int,
    val capacity: Int,
    private val memory: ChunkMemory,
    /** Runs on the releasing thread each time a chunk comes back to the stack, or room for a piece does: how a link starved of either wakes. */
    private val recycled: () -> Unit = {},
) {
    init {
        require(chunkSize > 0) { "chunkSize must be positive, was $chunkSize" }
        require(capacity in 1..MAX_CAPACITY) { "capacity must be in 1..$MAX_CAPACITY, was $capacity" }
    }

    /** The most chunks that readers have [taken over][takeOver] at once: with half of what the link holds a body of that size is kept with no copy. */
    val mostTaken: Int get() = capacity / 2

    /** The most chunks there ever are. */
    val slots: Int get() = capacity + mostTaken

    /** `tag shl 32 or (index + 1)`, `0` low bits for empty, or [CLOSED]. */
    private val head = AtomicLong(0L)

    /** `index + 1` of the chunk below each free chunk, `0` at the bottom. Written before the push that publishes it. */
    private val segments = AtomicArray<Segment?>(arrayOfNulls<Segment>((capacity + SEGMENT - 1) / SEGMENT))

    /**
     * What only a link whose readers keep chunks, or whose kept pieces are packed or counted, needs. A connection that never does pays for
     * none of it: one reference, [Rare], and the segments for the chunks past [capacity], which exist only while readers have taken over.
     */
    private class Rare(
        past: Int,
    ) {
        val taken = AtomicInt(0)

        /** Those lent that [Packing] moved kept bytes into. */
        val packed = AtomicInt(0)

        /** The pieces kept for a reader ([ReceiveChunk.keepUnread]) that it has neither let go of nor kept past its read. */
        val unread = AtomicInt(0)
        val segments = AtomicArray(Array(past) { NO_SEGMENT })
    }

    private val rareOnes = AtomicReference(NO_RARE)

    private fun rare(): Rare {
        val seen = rareOnes.load()
        if (seen !== NO_RARE) return seen
        rareOnes.compareAndSet(seen, Rare((slots + SEGMENT - 1) / SEGMENT - segments.size)).let { }
        return rareOnes.load()
    }

    /** The [SEGMENT] chunks' links and objects around [index], made with the first chunk made there: a pool of a thousand holds a few. */
    private class Segment {
        val below = AtomicIntArray(SEGMENT)
        val chunks = arrayOfNulls<ReceiveChunk>(SEGMENT)
    }

    private fun segment(index: Int): Segment {
        val number = index / SEGMENT
        if (number >= segments.size) return pastCapacity(number - segments.size)
        val seen = segments.loadAt(number)
        if (seen != null) return seen
        // Expects what was read, not a literal null: Kotlin/JS's fresh array slots are not `null` to a compare-and-set.
        segments.compareAndSetAt(number, seen, Segment()).let { }
        return segments.loadAt(number)!!
    }

    /** The segment of chunks that readers have taken over, past [capacity]. */
    private fun pastCapacity(at: Int): Segment {
        val table = rare().segments
        val seen = table.loadAt(at)
        if (seen !== NO_SEGMENT) return seen
        table.compareAndSetAt(at, seen, Segment()).let { }
        return table.loadAt(at)
    }

    private fun belowOf(index: Int): Int = segment(index).below.loadAt(index % SEGMENT)

    private fun chunkOf(index: Int): ReceiveChunk = segment(index).chunks[index % SEGMENT]!!

    private val created = AtomicInt(0)

    /** Chunks alive (created and not freed): what the pool retains. */
    val alive: Int get() = created.load() - freed.load()

    private val freed = AtomicInt(0)

    /**
     * Chunks lent and not taken over, and those taken over. A chunk is in one of them from before anyone else can hold it until after it is back
     * on the stack, so while [lent] is below [capacity] a chunk is on the stack or may be made: what [canLend] says stays true.
     */
    private val lent = AtomicInt(0)

    /** Whether a chunk can be lent now. Only the lane, by lending one, makes that untrue. */
    fun canLend(): Boolean = head.load() != CLOSED && lent.load() < capacity

    /** Chunks somebody holds, as of now: any other thread may just be giving one back. One that is just being taken over counts twice. */
    val lentNow: Int get() = lent.load() + takenNow()

    private fun takenNow(): Int = rareOnes.load().taken.load()

    /**
     * Whoever holds [chunk] keeps it past its read: whether it is the reader's from now on, so that the link may be lent another. False when
     * readers have [mostTaken] already: what is kept is then to be copied. Any thread.
     */
    fun takeOver(chunk: ReceiveChunk): Boolean {
        // A closed pool lends nothing more: nobody waits for the chunk.
        if (chunk.isTakenOver || head.load() == CLOSED) return true
        while (true) {
            val now = rare().taken.load()
            if (now >= mostTaken) return false
            if (rare().taken.compareAndSet(now, now + 1)) break
        }
        // The place first and then the chunk: one that says it is taken over has its place, whoever else keeps a piece of it.
        if (!chunk.takeOver()) {
            rare().taken.decrementAndFetch().let { }
            return true
        }
        lent.decrementAndFetch().let { }
        recycled()
        return true
    }

    /** Chunks that a read went into and that are not back: what kept bytes hold where they arrived. Any other thread may just be changing it. */
    val readInto: Int get() = lentNow - rareOnes.load().packed.load()

    /** [chunk], just lent and held by nobody else yet, is for [Packing], not for a read. */
    fun packs(chunk: ReceiveChunk) {
        chunk.use = ReceiveChunk.Use.Packed
        rare().packed.incrementAndFetch().let { }
    }

    /** The most pieces nobody has read while reads go on ([KeptMemory.PIECE]); one read's more when they came in that. */
    val mostUnread: Int get() = maxOf(1L, minOf(capacity.toLong() * chunkSize / KeptMemory.PIECE, Int.MAX_VALUE.toLong())).toInt()

    /** Those pieces, as of now: any thread may just be reading one. */
    val unreadNow: Int get() = rareOnes.load().unread.load()

    /** Whether there may be more of them. Only grows until the lane keeps one. */
    fun takesPieces(): Boolean = unreadNow < mostUnread

    internal fun pieceKept() {
        rare().unread.incrementAndFetch().let { }
    }

    /** The one that makes room for the next tells a lane that waits for it: the count passes the bound once, as the lane keeps none meanwhile. */
    internal fun pieceRead() {
        if (rare().unread.decrementAndFetch() == mostUnread - 1) recycled()
    }

    /** Whether every chunk is back on the stack, so that [trim] may give their memory back. */
    val allHome: Boolean get() = lentNow == 0

    /**
     * Lends a chunk with one holder: [lent] with it, [exhausted] when [capacity] chunks are out and not taken over, [closed] after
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
            if (lent.load() >= capacity) return TAKE_EXHAUSTED
            val top = (h and LOW).toInt()
            if (top == 0) {
                val made = create()
                // None could be made: one came back since the stack was seen empty.
                if (made == NONE_MADE) continue
                return made
            }
            val index = top - 1
            val next = (h and TAG) + TAG_ONE or belowOf(index).toLong()
            if (head.compareAndSet(h, next)) {
                lent.incrementAndFetch().let { }
                chunkOf(index).lend()
                return index
            }
        }
    }

    private fun create(): Int {
        val n = created.load()
        if (n >= capacity + takenNow()) return NONE_MADE
        // Counted once it is there: the factory may throw.
        val chunk = ReceiveChunk(this, n, allocateMemory())
        segment(n).chunks[n % SEGMENT] = chunk
        created.store(n + 1)
        lent.incrementAndFetch().let { }
        chunk.lend()
        return n
    }

    @PublishedApi
    internal fun chunkAt(index: Int): ReceiveChunk = chunkOf(index)

    /** The last holder of [chunk] let go: back on the stack, or freed if the pool closed. */
    internal fun recycle(chunk: ReceiveChunk) {
        val index = chunk.index
        if (chunk.use == ReceiveChunk.Use.Packed) rare().packed.decrementAndFetch().let { }
        // Asked before the chunk is back, when it is lent to somebody else.
        val from = if (chunk.isTakenOver) rare().taken else lent
        while (true) {
            val h = head.load()
            if (h == CLOSED) {
                free(chunk)
                from.decrementAndFetch().let { }
                return
            }
            segment(index).below.storeAt(index % SEGMENT, (h and LOW).toInt())
            if (head.compareAndSet(h, (h and TAG) + TAG_ONE or (index + 1).toLong())) break
        }
        from.decrementAndFetch().let { }
        recycled()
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
        freed.incrementAndFetch().let { }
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
        residentCount.decrementAndFetch().let { }
        memory.free(buffer)
    }

    internal fun allocateMemory(): PlatformBuffer {
        val made = memory.allocate(chunkSize)
        residentCount.incrementAndFetch().let { }
        return made
    }

    @PublishedApi
    internal companion object {
        const val MAX_CAPACITY = (1 shl 30)

        private const val SEGMENT = 32

        /** What a pool whose readers keep nothing has: counts that stay zero, because only [rare] writes, and only a made one. */
        private val NO_RARE = Rare(0)

        /** A segment not made yet, in the table of those past the capacity. */
        private val NO_SEGMENT = Segment()
        const val TAKE_EXHAUSTED = -1
        const val TAKE_CLOSED = -2
        private const val NONE_MADE = -3
        private const val CLOSED = -1L
        private const val LOW = 0xFFFF_FFFFL
        private const val TAG = LOW shl 32
        private const val TAG_ONE = 1L shl 32
    }
}

/**
 * One fixed-size chunk of a [ReceiveChunkPool]: its [buffer] and how many hold it. The link holds it while reading
 * into it and lending it; each [keep] adds a holder until what it gave is released. The last release returns it.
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

    /** What the chunk was lent for. */
    internal enum class Use { Read, Packed }

    /** Written by the one who acquires, before anyone else holds the chunk. */
    internal var use = Use.Read

    /** How often the chunk was lent: whoever let go of it knows by this whether it is still the one it held. Only the one who acquires asks. */
    internal var lends = 0
        private set

    /** Whose the chunk is: the link's, which was lent it, or its reader's ([ReceiveChunkPool.takeOver]). */
    private enum class Owner { Link, Reader }

    private val owner = AtomicReference(Owner.Link)

    internal val isTakenOver: Boolean get() = owner.load() == Owner.Reader

    /** Whether this call made it the reader's. Only a holder may ask. */
    internal fun takeOver(): Boolean = owner.compareAndSet(Owner.Link, Owner.Reader)

    internal fun lend() {
        lends++
        use = Use.Read
        owner.store(Owner.Link)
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
                spares--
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

    /**
     * Adds a holder if somebody still holds the chunk: false once it went back. Only the one who acquires from the pool may ask, for a chunk
     * it has not acquired again since it let go of it: nobody else lends it, so the bytes a holder keeps are still the ones it was lent with.
     */
    fun retainIfHeld(): Boolean {
        while (true) {
            val n = holders.load()
            if (n <= 0) return false
            if (holders.compareAndSet(n, n + 1)) return true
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
     * Keeps the [length] bytes at [offset] of [buffer] as a [ByteSegments] that holds this chunk until released. Called on the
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
    ): ByteSegments = keep(offset, length, credit, wake, KeptSlice.Counted.No, NoFlow)

    /** As [keep], for a reader: it is one of the pool's [ReceiveChunkPool.unreadNow], and of [of]'s, until that reads it. */
    fun keepUnread(
        offset: Int,
        length: Int,
        credit: Credit = Uncounted,
        wake: LaneWake = NoWake,
        of: Backlog = NoFlow,
    ): ByteSegments {
        pool.pieceKept()
        if (of !== NoFlow) of.keeps()
        return keep(offset, length, credit, wake, KeptSlice.Counted.Unread, of)
    }

    private fun keep(
        offset: Int,
        length: Int,
        credit: Credit,
        wake: LaneWake,
        counted: KeptSlice.Counted,
        of: Backlog,
    ): ByteSegments {
        retain()
        val slice = popSpare() ?: newSlice()
        slice.open(offset, length, credit, wake, counted, of)
        // One run over the slice: closing the segments frees the slice, which pays the credit and returns the chunk.
        return byteSegmentsOfChunk(slice)
    }

    /** The slices made that come back as spares: at most [MOST_SPARES], so a chunk that once held thousands of tiny pieces does not keep them. Lane only. */
    private var spares = 0

    private fun newSlice(): KeptSlice {
        if (spares >= MOST_SPARES) return KeptSlice(this, pool, wholeView(), KeptSlice.After.Gone)
        spares++
        return KeptSlice(this, pool, wholeView(), KeptSlice.After.Spare)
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

        /** Pieces of a chunk held at once whose slices are used again; what more there are at once are made for it. */
        const val MOST_SPARES = 256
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
    private val pool: ReceiveChunkPool,
    private val view: PlatformBuffer,
    private val after: After,
) : PlatformBuffer by view,
    BufferWrapper,
    CreditedRun {
    /** What becomes of the slice once it is released: opened again, or gone with its view. */
    enum class After { Spare, Gone }

    /** Whether the open piece is one of the pool's [ReceiveChunkPool.unreadNow]. */
    enum class Counted { No, Unread }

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
    private var counted = Counted.No
    private var flow = NoFlow

    /** The next spare slice of [chunk]; meaningful only while this one is spare. */
    internal var nextSpare: KeptSlice? = null

    internal fun open(
        offset: Int,
        length: Int,
        credit: Credit,
        wake: LaneWake,
        counted: Counted,
        of: Backlog,
    ) {
        view.setLimit(offset + length)
        view.position(offset)
        this.length = length
        this.credit = credit
        this.wake = wake
        this.counted = counted
        flow = of
        turn.store(turn.load() + 1)
    }

    /** Whether the holder may keep the piece past its read; else it is to copy it ([ReceiveChunkPool.takeOver]). */
    fun mayBeKept(): Boolean = pool.takeOver(chunk)

    override fun payCreditNow() {
        // The holder calls this before it releases the slice, itself or on a thread it handed the slice to: the release that follows
        // then reads Uncounted and pays nothing, and the piece is the holder's to bound.
        if (counted == Counted.Unread) {
            counted = Counted.No
            isRead(flow)
        }
        val to = credit
        if (to === Uncounted) return
        credit = Uncounted
        to.released(length.bytes, wake)
    }

    private fun isRead(of: Backlog) {
        if (of !== NoFlow) of.read()
        pool.pieceRead()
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
        val wasUnread = counted == Counted.Unread
        val of = flow
        when (after) {
            After.Spare -> chunk.pushSpare(this)
            After.Gone -> freeView()
        }
        chunk.release()
        // Before the credit: the lane that takes it looks at how many pieces are left.
        if (wasUnread) isRead(of)
        if (to !== Uncounted) to.released(bytes.bytes, wakes)
    }
}

/** The credit of a slice kept without one: never added to. */
private val Uncounted = Credit()

private val NoWake = LaneWake { }

/** Of a piece kept for no flow: never counted on. */
private val NoFlow = Backlog()
