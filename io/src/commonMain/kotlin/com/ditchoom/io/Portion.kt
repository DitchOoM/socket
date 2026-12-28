@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.sansio.EngineApi

/**
 * The bytes of one [ByteLink.write]: at most [MOST_BYTES] of what is to go out. Only this module makes them, by cutting, so a link cannot
 * be given a whole body however large the buffer it is in, and each write that is over is progress to report.
 *
 * The bound is OkHttp's: its socket sink times each write of at most `TIMEOUT_WRITE_SIZE` = 64 KiB on its own
 * (okio, `AsyncTimeout.sink`), so a large body on a slow link may take any time while it moves.
 *
 * Its memory is lent, and its owner may want it back while the link still has bytes of it to send ([letGo]). A link that reads it in steps,
 * with waits between them (TLS, which seals a record at a time), makes each step between [begin] and [rest]: at rest the bytes that are left
 * can be swapped for a copy, and the next step reads that.
 */
@EngineApi
class Portion internal constructor(
    /** Where a copy of what is left lives. */
    internal val copies: BufferFactory = BufferFactory.Default,
) : LetsGo {
    internal val cut = ArrayList<ReadBuffer>(INITIAL_SEGMENTS)

    /** The bytes, in order, each buffer from its position up to its limit. */
    val segments: List<ReadBuffer> get() = cut

    /** How many bytes [segments] hold. */
    var size: Int = 0
        internal set

    /** Whether a write of it is under way: from its cutting until it is [over]. */
    internal val isUnderWay: Boolean get() = size > 0

    /** Who may look at the memory now: a step of the link's, or the owner that takes it back. Neither waits for the peer while it has the turn. */
    internal val turns = LentTurns()

    /** The number of the last granted write whose segments are open for cutting ([Portions.open]). In the turn at [Place.Cuts]. */
    internal var opened = 0

    /** Who reads the memory between two steps; once it was let go of, [WasLetGoOf]. In that turn. */
    private var reader: LetsGo = LetsGo.NoMemory

    /** [cut] is no memory of anybody else's: it is [own], a copy of what was left, or the reader has made one of its own. */
    private class WasLetGoOf(
        val own: ReadBuffer,
    ) : LetsGo {
        override suspend fun letGo() = Unit
    }

    /** The segment under way. The link's. */
    private var at = 0

    /** The memory is read by no one from the return on: what is left of it, if anything, goes out from a copy. */
    override suspend fun letGo() {
        val now = turns.holding(Place.Step) { reader.also { if (it === LetsGo.NoMemory) reader = WasLetGoOf(copyOfWhatIsLeft()) } }
        if (now === LetsGo.NoMemory || now is WasLetGoOf) return
        now.letGo()
        turns.holding(Place.Step) { reader = WasLetGoOf(ReadBuffer.EMPTY_BUFFER) }
    }

    private fun copyOfWhatIsLeft(): ReadBuffer {
        var left = 0
        for (i in cut.indices) left += cut[i].remaining()
        val copy = if (left == 0) ReadBuffer.EMPTY_BUFFER else copies.allocate(left.bytes).also { it.writeAll(cut) }
        cut.clear()
        if (left > 0) cut.add(copy)
        at = 0
        return copy
    }

    private fun PlatformBuffer.writeAll(segments: List<ReadBuffer>) {
        for (i in segments.indices) write(segments[i])
        resetForRead()
    }

    /** Begins a step: whether bytes are left. If so [current] has the next of them, and is the link's until [rest]. */
    @InternalIoApi
    suspend fun begin(): Boolean = if (turns.tryTake(Place.Step)) hasCurrent() else beginAfterWaiting()

    /** Apart from [begin], which allocates nothing when the turn is free. */
    private suspend fun beginAfterWaiting(): Boolean {
        turns.take(Place.Step)
        return hasCurrent()
    }

    /** A step over all of [segments] with no wait: false when the memory is being taken back this moment, and no step was begun. */
    @InternalIoApi
    fun beginNow(): Boolean = turns.tryTake(Place.Step)

    private fun hasCurrent(): Boolean {
        while (at < cut.size && !cut[at].hasRemaining()) at++
        if (at < cut.size) return true
        rest()
        return false
    }

    /** The segment to read on, between [begin] and [rest]: the link moves its position past what it took. */
    @InternalIoApi
    val current: ReadBuffer get() = cut[at]

    /**
     * In a step: all of it went, so each buffer is behind its bytes. Not one that was let go of: its owner has it back, and has set its
     * position by itself.
     */
    internal fun wentWhole() {
        if (reader is WasLetGoOf) return
        for (i in cut.indices) cut[i].position(cut[i].limit())
    }

    /** Ends a step: the link reads nothing of the memory until the next [begin]. */
    @InternalIoApi
    fun rest() = turns.give(Place.Step)

    /** Ends a step after which [by] reads the memory, in a way of its own, until the write is over. */
    internal fun passTo(by: LetsGo) {
        if (reader !is WasLetGoOf) reader = by
        turns.give(Place.Step)
    }

    /** This write is over, or its bytes are another's: with no write under way. */
    internal fun over() {
        cut.clear()
        size = 0
        at = 0
        val was = reader
        reader = LetsGo.NoMemory
        if (was is WasLetGoOf) was.own.freeIfNeeded()
    }

    companion object {
        const val MOST_BYTES: Int = 64 * 1024
        private const val INITIAL_SEGMENTS = 4
    }
}

/** What reads the memory of a write under way. */
@EngineApi
fun interface LetsGo {
    /** Returns once nothing reads that memory: what is left of the write goes out from a copy, and does not wait for the peer. */
    suspend fun letGo()

    companion object {
        /** Reads no memory. */
        internal val NoMemory = LetsGo { }
    }
}

/**
 * Cuts what one flush left to write into [Portion]s, by moving the position and limit of each buffer: no byte is copied and, once warm,
 * nothing is allocated. One portion at a time; the buffers are its caller's again after the last.
 *
 * The writer cuts and writes; another coroutine may take a buffer back meanwhile ([letGo]). Each has the turn at [Place.Cuts] while it looks at the segments,
 * and the writer gives it up for the write itself.
 */
@OptIn(EngineApi::class)
internal class Portions(
    copies: BufferFactory = BufferFactory.Default,
) {
    val portion = Portion(copies)

    /** The caller's list, until one of its buffers is let go of: then [WithCopies]. */
    private var from: List<ReadBuffer> = emptyList()

    /** The caller's segments, with copies in the places of what was let go of. */
    private class WithCopies(
        private val segments: MutableList<ReadBuffer>,
    ) : List<ReadBuffer> by segments {
        private val copies = ArrayList<ReadBuffer>()

        fun swap(
            at: Int,
            copy: ReadBuffer,
        ) {
            segments[at] = copy
            copies.add(copy)
        }

        fun free() {
            for (i in copies.indices) copies[i].freeIfNeeded()
        }
    }

    private var index = 0
    private var at = 0
    private var end = 0

    /** Starts on [segments]: whether there is a first portion, which is then the write under way. */
    fun begin(
        segments: List<ReadBuffer>,
        number: Int,
    ): Boolean {
        open(segments, number)
        return goOn(ended = false)
    }

    /** The writer that begins on write [number], or an owner that wants memory of it back before that: the first of them starts on [segments]. */
    private fun open(
        segments: List<ReadBuffer>,
        number: Int,
    ) {
        // A difference, as the number may wrap.
        if (number - portion.opened <= 0) return
        portion.opened = number
        of(segments)
    }

    /** The write under way is over: whether there is another, which is then the one under way. The buffers are let go of when there is none. */
    fun goOn(ended: Boolean): Boolean {
        if (!ended && hasNext()) {
            next()
            return true
        }
        clear()
        return false
    }

    /** Starts on the remaining bytes of [segments]. */
    fun of(segments: List<ReadBuffer>) {
        from = segments
        index = 0
        openSegment()
    }

    private fun openSegment() {
        while (index < from.size) {
            val b = from[index]
            at = b.position()
            end = b.limit()
            if (at < end) return
            index++
        }
    }

    /** Whether bytes are left to cut. */
    fun hasNext(): Boolean = index < from.size

    /** The next bytes, at most [Portion.MOST_BYTES]; the portion before it is over. */
    fun next(): Portion {
        portion.over()
        val cut = portion.cut
        var room = Portion.MOST_BYTES
        while (room > 0 && index < from.size) {
            val b = from[index]
            val n = minOf(room, end - at)
            // The limit first: a link may have moved the position to the end of the portion before.
            b.setLimit(at + n)
            b.position(at)
            cut.add(b)
            at += n
            room -= n
            // The rest of this buffer is the next portion's: a buffer is in one portion at a time.
            if (at < end) break
            index++
            openSegment()
        }
        portion.size = Portion.MOST_BYTES - room
        return portion
    }

    /** Lets go of the buffers. */
    fun clear() {
        val was = from
        from = emptyList()
        index = 0
        portion.over()
        if (was is WithCopies) was.free()
    }

    /**
     * Any coroutine: [link] reads nothing of [lent] from the return on, if it says so. Of the segments not cut yet those that are [lent] are
     * copied; of the write under way, which may name it too, all that is left. [segments] are those of write [number], as they were granted:
     * a write is under way from its grant, whether its writer has begun on it or not.
     */
    suspend fun letGo(
        lent: ReadBuffer,
        link: ByteLink,
        segments: List<ReadBuffer>,
        number: Int,
    ): LetGo {
        portion.turns.holding(Place.Cuts) {
            open(segments, number)
            // First, so that nobody reads a buffer whose limit moves here: the write under way may have a part of one that is half cut.
            if (portion.isUnderWay && link.letGo(portion) == LetGo.WithTheWrite) return LetGo.WithTheWrite
            for (i in index until from.size) {
                val b = from[i]
                if (!b.isThe(lent)) continue
                if (i == index) {
                    b.setLimit(end)
                    b.position(at)
                }
                val copy = portion.copies.allocate(b.remaining().bytes)
                copy.write(b)
                copy.resetForRead()
                val now = from
                val swapped = if (now is WithCopies) now else WithCopies(now.toMutableList()).also { from = it }
                swapped.swap(i, copy)
                if (i == index) openSegment()
            }
            return LetGo.Now
        }
    }
}

/** Whether both are the same memory of a caller's, as it was lent. */
internal fun ReadBuffer.isThe(lent: ReadBuffer): Boolean = this === lent || unwrapFully() === lent.unwrapFully()

/** Writes every remaining byte of [segments], a [Portion] at a time, and tells [to] once: what a caller without a pump does. */
@InternalIoApi
suspend fun ByteLink.writeAll(
    segments: List<ReadBuffer>,
    to: LinkWrites,
) = LentWrites(this).writeAll(segments, to)

/** The writes of a link without a pump, whose memory can be taken back: what a test of a link does. One coroutine writes; another may [letGo]. */
@InternalIoApi
class LentWrites(
    private val link: ByteLink,
    copies: BufferFactory = BufferFactory.Default,
) {
    private val portions = Portions(copies)

    /** Writes every remaining byte of [segments], a [Portion] at a time, and tells [to] once. */
    suspend fun writeAll(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        var ended = false
        val each =
            object : LinkWrites {
                override fun written() = Unit

                override fun ended(end: com.ditchoom.outcome.End) {
                    ended = true
                    to.ended(end)
                }
            }
        var left = portions.portion.turns.holding(Place.Cuts) { portions.begin(segments, portions.portion.opened + 1) }
        while (left) {
            link.write(portions.portion, each)
            left = portions.portion.turns.holding(Place.Cuts) { portions.goOn(ended) }
        }
        if (!ended) to.written()
    }

    /** As the pump: the link reads nothing of [lent] from the return on, if it answers [LetGo.Now]. */
    suspend fun letGo(lent: ReadBuffer): LetGo = portions.letGo(lent, link, emptyList(), portions.portion.opened)
}
