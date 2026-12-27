@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Unread

/**
 * The memory a link needs for pieces nobody reads, on a link whose flows share the read buffers ([Backlog]).
 *
 * A piece kept where it arrived keeps its whole read buffer, whatever else lay in that. So once kept bytes hold a sixteenth of the link's
 * read buffers, a piece whose reader has not read what came before is copied, once, into a buffer of its own flow, packed with the others
 * of that flow, and so is a piece smaller than an eighth of a buffer, into one that such pieces share. Once they hold an eighth, every
 * piece is. A reader that keeps up is therefore copied for only while others hold that eighth, or for small pieces once they hold half of
 * it, and nobody is while they hold less.
 *
 * With `B` the size of a read buffer and `L` what the link may hold, all that kept pieces take is at most
 *
 *     L / 8  +  the bytes not read  +  2 * B for each flow that has some
 *
 * (a flow's first piece, and the last buffer of its own, which is not full). Two things are outside it: pieces of less than 16 bytes, of
 * which a buffer takes `B / 16` and no more, and what a reader keeps past its read (`retain()`), which is its own to bound: it takes no read buffer from the link ([ReceiveChunkPool.takeOver]).
 *
 * A piece is also an object, of some hundred bytes whatever its size. So a link reads on only while there is at most one unread piece for each
 * KiB it may hold (`L / 1024`, and what one read brings), which keeps the objects below `L` as well. A reader that keeps a piece past its read
 * has read it.
 *
 * A link whose windows need all of `L` does not come to that bound, so many small pieces of one flow never stop the others, nor the credit that
 * its own reader may be waiting for: once half of the bound is there, a flow with `B / 1024` pieces unread gets the next smaller than 2 KiB
 * joined to one ([com.ditchoom.sansio.Inlet.gather]). That is at most `L / 2048` pieces, `B / 1024 + 1` for each flow and one for each 2 KiB unread.
 */
@InternalIoApi
object KeptMemory {
    /** The least a link may hold ([com.ditchoom.sansio.Limits.maxHeldBytes]) so that [flows] with [unread] bytes in all never stop its reads. */
    fun linkFor(
        unread: Long,
        flows: Int,
        readBuffer: Long,
    ): Long {
        // And two buffers for the read under way: the one it goes into, and the one the small pieces share.
        val packed = unread + 2L * (flows + 1L) * readBuffer
        return packed + packed / (BY_REFERENCE - 1) + readBuffer
    }

    /**
     * What a link may hold ([limits]) for a session whose windows bring [unread]: the owner's bound when it set one, else what the windows need,
     * which is more than the default for a client with many streams and less for a server. A session that says nothing has the default.
     */
    internal fun boundFor(
        limits: Limits,
        unread: Unread,
        readBuffer: Long,
    ): Long {
        val owners = limits.maxHeldBytes
        return when {
            unread is Unread.AtMost && owners == Limits.Default.maxHeldBytes ->
                linkFor(
                    unread.octets.inWholeBytes,
                    unread.flows,
                    readBuffer,
                )
            else -> owners.inWholeBytes
        }
    }

    /** A link may have one unread piece for each so many bytes it may hold. */
    internal const val PIECE = 1024

    /** One [BY_REFERENCE]th of the link's buffers at most holds pieces where they arrived. */
    internal const val BY_REFERENCE = 8

    /** From one [MANY]th of the pieces a link may have on, those smaller than [JOINED] of a reader that has some are joined. */
    internal const val MANY = 2

    internal const val JOINED = 2048

    /** From one [SCARCE]th on, pieces of a reader that is behind are packed. */
    internal const val SCARCE = 16

    /** Smaller than one [SMALL]th of a buffer is small. */
    internal const val SMALL = 8
}

/** Packs kept pieces as [KeptMemory] says. Lane only, as the one who acquires from [pool]. */
@OptIn(InternalIoApi::class)
internal class Packing(
    private val pool: ReceiveChunkPool,
    private val wake: LaneWake,
) {
    private val scarce = maxOf(1, pool.capacity / KeptMemory.SCARCE)
    private val mostRead = maxOf(1, pool.capacity / KeptMemory.BY_REFERENCE)
    private val small = maxOf(1, pool.chunkSize / KeptMemory.SMALL)
    private val mostPieces = maxOf(1, pool.chunkSize / 16)

    private val many = pool.mostUnread / KeptMemory.MANY

    /** So many pieces a reader has before any is held back for it: more than one that waits for the next can have in hand. */
    private val before = maxOf(LEAST_BEFORE, pool.chunkSize / KeptMemory.PIECE)

    /** Where the first small piece of a flow goes. */
    private val shared = Pack()

    /** Whether [length] bytes of the flow of [backlog] stay where they arrived. */
    fun leaves(
        length: Int,
        backlog: Backlog,
    ): Boolean {
        val held = pool.readInto
        return held < scarce || (held < mostRead && backlog.unread == 0L && length >= small)
    }

    /** Whether a buffer has room for the flow's next bytes, which is then held until [pack]. False when every buffer is held. */
    fun hasRoom(
        length: Int,
        backlog: Backlog,
    ): Boolean {
        val pack = packOf(length, backlog)
        return pack.goesOn() || pack.begins()
    }

    /** Copies the first of the [length] bytes at [at] of [from], as many as go into the flow's buffer, and answers them with [credit]. */
    fun pack(
        from: ReadBuffer,
        at: Int,
        length: Int,
        credit: Credit,
        backlog: Backlog,
    ): ByteSegments = packOf(length, backlog).add(from, at, length, credit, backlog)

    /** Whether [length] bytes of the flow of [backlog] are to be joined with its next: then its buffer has room and is held until [gather]. */
    fun gathers(
        length: Int,
        backlog: Backlog,
    ): Boolean {
        if (length == 0 || length >= KeptMemory.JOINED || backlog.pieces < before || pool.unreadNow < many) return false
        val pack = ownOf(backlog)
        return pack.goesOn() || pack.begins()
    }

    /** Copies the first of the [length] bytes at [at] of [from] behind the flow's gathered ones, as many as go into its buffer: how many. */
    fun gather(
        from: ReadBuffer,
        at: Int,
        length: Int,
        backlog: Backlog,
    ): Int = ownOf(backlog).gather(from, at, length)

    // Only small ones share: a buffer is held by any piece in it, and a large one read at once would leave the small ones a buffer each.
    private fun packOf(
        length: Int,
        backlog: Backlog,
    ): Pack = if (backlog.unread == 0L && length < small) shared else ownOf(backlog)

    private fun ownOf(backlog: Backlog): Pack {
        val place = backlog.place
        return if (place is Pack) place else Pack().also { backlog.place = it }
    }

    /**
     * The buffer pieces are put into one behind the other, as long as one of them holds it: nothing else does, so nobody has to give it back,
     * and once it went home a [ReceiveChunk.lends] of its own tells it from what the pool made of it since.
     */
    inner class Pack : Backlog.Place {
        private lateinit var chunk: ReceiveChunk
        private var lent = NEVER
        private var tail = 0
        private var pieces = 0

        /** The last [gathered] bytes before [tail] are in no piece yet. The chunk is held for them. */
        override var gathered = 0
            private set

        /** Whether the next piece goes behind the last. */
        fun goesOn(): Boolean = lent != NEVER && tail < pool.chunkSize && pieces < mostPieces && chunk.lends == lent && chunk.retainIfHeld()

        fun begins(): Boolean = pool.acquire({ begin(it) }, { false }, { false })

        private fun begin(empty: ReceiveChunk): Boolean {
            pool.packs(empty)
            chunk = empty
            lent = empty.lends
            tail = 0
            pieces = 0
            return true
        }

        fun add(
            from: ReadBuffer,
            at: Int,
            length: Int,
            credit: Credit,
            backlog: Backlog,
        ): ByteSegments {
            val fits = copy(from, at, length)
            val piece = chunk.keepUnread(tail - fits, fits, credit, wake, backlog)
            pieces++
            chunk.release()
            return piece
        }

        private fun copy(
            from: ReadBuffer,
            at: Int,
            length: Int,
        ): Int {
            val fits = minOf(length, pool.chunkSize - tail)
            val to = chunk.buffer
            to.position(0)
            to.setLimit(to.capacity)
            to.position(tail)
            to.write(from, at, fits)
            tail += fits
            return fits
        }

        fun gather(
            from: ReadBuffer,
            at: Int,
            length: Int,
        ): Int {
            val fits = copy(from, at, length)
            // One hold for all that is gathered: the first's stays.
            if (gathered > 0) chunk.release()
            gathered += fits
            return fits
        }

        override fun isDue(of: Backlog): Boolean =
            gathered >= KeptMemory.JOINED || (gathered > 0 && (tail == pool.chunkSize || of.pieces < before))

        override fun handUp(
            of: Backlog,
            credit: Credit,
        ): ByteSegments {
            val piece = chunk.keepUnread(tail - gathered, gathered, credit, wake, of)
            gathered = 0
            pieces++
            chunk.release()
            return piece
        }
    }

    private companion object {
        /** No chunk was ever lent so often. */
        const val NEVER = 0

        /** A read holds one piece while it waits for the next, and the runs in hand are at most four. */
        const val LEAST_BEFORE = 8
    }
}
