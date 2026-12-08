package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.core.observe.CallerSide

/** Where a value's chain starts: in the rest of the queue's open chunk, or in a fresh chunk. */
internal enum class ChainStart { InOpen, Fresh }

/** Whether a value position is kept in a link, or only counted, past the most a value may take. */
internal enum class LinkPlacement { Kept, Counted }

/**
 * The chunks one stream value is written over, in order: the rest of the queue's open chunk ([beginIn]) or a fresh
 * chunk ([beginFresh]), then a fresh pool chunk each time the chain fills, each at least doubling it, so a value up to
 * [most] takes few slots and no chunk is grown or copied. One link is aimed at: the one the last write went to.
 */
@CallerSide
internal class ChainLinks(
    private val most: Int,
    private val fresh: (Int) -> PlatformBuffer,
    private val release: (PlatformBuffer) -> Unit,
) {
    /** The links' chunks, the first [count] of them this value's; places past it hold chunks of earlier values, unread. */
    private var chunks: Array<PlatformBuffer> = emptyArray()
    private var count = 0

    /** Where in its chunk each link starts. */
    private var starts = IntArray(LINKS)

    /** The value position each link starts at; the entry after the last link is the chain's end. */
    private var bases = IntArray(LINKS + 1)
    private var start = ChainStart.Fresh
    private var hint = 0
    private var link = 0

    /** Where in its chunk the aimed link starts, and the value positions it holds, from [linkBase] until [linkEnd]. */
    var linkStart = 0
        private set
    var linkBase = 0
        private set
    var linkEnd = 0
        private set

    /** Starts a value in [room] bytes of the open chunk [open] from [from]; [hint] sizes the fresh chunks after it. */
    fun beginIn(
        open: PlatformBuffer,
        from: Int,
        room: Int,
        hint: Int,
    ) {
        restart(ChainStart.InOpen, hint)
        add(open, from, minOf(room, most))
    }

    /** Starts a value in a fresh chunk sized by [hint]. */
    fun beginFresh(hint: Int) {
        restart(ChainStart.Fresh, hint)
        val chunk = fresh(hint.coerceIn(1, most))
        add(chunk, 0, minOf(chunk.limit(), most))
    }

    private fun restart(
        from: ChainStart,
        hint: Int,
    ) {
        count = 0
        start = from
        this.hint = hint
        bases[0] = 0
    }

    /** The aimed link's chunk. */
    fun aimed(): PlatformBuffer = chunks[link]

    /** Aims at the link holding value position [index], adding fresh links up to it: [LinkPlacement.Counted] past [most]. */
    fun locate(index: Int): LinkPlacement {
        if (index in linkBase until linkEnd) return LinkPlacement.Kept
        if (index >= most) return LinkPlacement.Counted
        if (index < bases[count]) {
            var at = 0
            while (index >= bases[at + 1]) at++
            aimAt(at)
            return LinkPlacement.Kept
        }
        while (index >= bases[count]) {
            val end = bases[count]
            val chunk = fresh(maxOf(hint - end, end).coerceIn(1, most - end))
            add(chunk, 0, minOf(chunk.limit(), most - end))
        }
        return LinkPlacement.Kept
    }

    /** Pool memory for a run the writer encodes aside, given back with [giveBack]. */
    fun aside(size: Int): PlatformBuffer = fresh(size)

    fun giveBack(chunk: PlatformBuffer) = release(chunk)

    fun startedIn(): ChainStart = start

    fun count(): Int = count

    fun chunkOf(at: Int): PlatformBuffer = chunks[at]

    /** Where in its chunk link [at] starts. */
    fun startOf(at: Int): Int = starts[at]

    /** The bytes of a value of [needed] bytes that link [at] holds. */
    fun bytesIn(
        at: Int,
        needed: Int,
    ): Int = (needed - bases[at]).coerceIn(0, bases[at + 1] - bases[at])

    /** The fresh links holding bytes of a value of [needed] bytes: each takes a slot of the queue. */
    fun freshHolding(needed: Int): Int {
        var held = 0
        for (at in firstFresh() until count) if (bytesIn(at, needed) > 0) held++
        return held
    }

    /** The value is dropped: the fresh chunks go back and the open chunk's position is where the value started. */
    fun abandon() {
        for (at in firstFresh() until count) release(chunks[at])
        when (start) {
            ChainStart.InOpen -> if (count > 0) chunks[0].position(starts[0])
            ChainStart.Fresh -> Unit
        }
        count = 0
    }

    /** The chunks are the queue's now. */
    fun handedOn() {
        count = 0
    }

    private fun firstFresh(): Int =
        when (start) {
            ChainStart.InOpen -> 1
            ChainStart.Fresh -> 0
        }

    private fun add(
        chunk: PlatformBuffer,
        from: Int,
        room: Int,
    ) {
        val at = count
        if (at == chunks.size) {
            val was = chunks
            chunks = Array(maxOf(LINKS, at * 2)) { if (it < at) was[it] else chunk }
        }
        if (at == starts.size) {
            starts = starts.copyOf(at * 2)
            bases = bases.copyOf(at * 2 + 1)
        }
        chunks[at] = chunk
        count = at + 1
        starts[at] = from
        bases[at + 1] = bases[at] + room
        aimAt(at)
    }

    private fun aimAt(at: Int) {
        link = at
        linkStart = starts[at]
        linkBase = bases[at]
        linkEnd = bases[at + 1]
    }

    private companion object {
        /** Links a chain starts with room for; a 1 MiB value of chunks that each double the chain needs about seven. */
        const val LINKS = 8
    }
}
