package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.EngineApi

/**
 * The bytes of one [ByteLink.write]: at most [MOST_BYTES] of what is to go out. Only this module makes them, by cutting, so a link cannot
 * be given a whole body however large the buffer it is in, and each write that is over is progress to report.
 *
 * The bound is OkHttp's: its socket sink times each write of at most `TIMEOUT_WRITE_SIZE` = 64 KiB on its own
 * (okio, `AsyncTimeout.sink`), so a large body on a slow link may take any time while it moves.
 */
@EngineApi
class Portion internal constructor() {
    internal val cut = ArrayList<ReadBuffer>(INITIAL_SEGMENTS)

    /** The bytes, in order, each buffer from its position up to its limit. */
    val segments: List<ReadBuffer> get() = cut

    /** How many bytes [segments] hold. */
    var size: Int = 0
        internal set

    companion object {
        const val MOST_BYTES: Int = 64 * 1024
        private const val INITIAL_SEGMENTS = 4
    }
}

/**
 * Cuts what one flush left to write into [Portion]s, by moving the position and limit of each buffer: no byte is copied and, once warm,
 * nothing is allocated. One portion at a time; the buffers are its caller's again after the last.
 */
internal class Portions {
    private val portion = Portion()
    private var from: List<ReadBuffer> = emptyList()
    private var index = 0
    private var at = 0
    private var end = 0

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
        val cut = portion.cut
        cut.clear()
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
        from = emptyList()
        index = 0
        portion.cut.clear()
    }
}

/** Writes every remaining byte of [segments], a [Portion] at a time, and tells [to] once: what a caller without a pump does. */
@InternalIoApi
suspend fun ByteLink.writeAll(
    segments: List<ReadBuffer>,
    to: LinkWrites,
) {
    val portions = Portions()
    portions.of(segments)
    var ended = false
    val each =
        object : LinkWrites {
            override fun written() = Unit

            override fun ended(end: com.ditchoom.outcome.End) {
                ended = true
                to.ended(end)
            }
        }
    while (!ended && portions.hasNext()) write(portions.next(), each)
    if (!ended) to.written()
}
