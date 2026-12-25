@file:OptIn(InternalBufferApi::class, com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume

/**
 * One link of a replay, driven the way a pump drives it: the session's [Driven] is called with the bytes the recording says
 * arrived (after what the machine left unread), the room the recording says there was, and the end the recording says came, each at the
 * time the recording gives that call: a caller's fact beside it can be later than that.
 * No call is made by itself: a turn is what the recording says it is. Every buffer it makes is [memory]'s and is given back
 * when its call returns, or when the machine lets go of what it kept.
 */
internal class ReplayLink(
    private val driven: Driven,
    private val memory: BufferFactory,
    done: Continuation<Failure>,
    /** The credits known to the session's links so far: one numbered on an earlier link stays that link's. */
    private val known: MutableList<Credit>,
) {
    /** Who waits for the link to be over, until told. */
    private val waiting = arrayListOf(done)

    /** Whether the transport still runs this link. */
    val isRun: Boolean get() = waiting.isNotEmpty()

    // At most one: what the machine left unread of the last offer.
    private val left = ArrayList<PlatformBuffer>(1)
    private val unread get() = left.firstOrNull()

    /** Every credit a machine first passed to `keep` on this link, in the order it did: what a recording numbers them by. */
    private val credits = ArrayList<Credit>()

    /** How many times the session woke the lane; a wake runs nothing (a turn is what the recording says it is). */
    var wakes = 0
        private set

    private val wake = LaneWake { wakes++ }

    private var wroteEver = 0L

    /** The link is up: the machine's stack is reached, and the first turn is the recording's to give. */
    fun open(now: Nanos) = driven.opened(LinkInfo.ByteStream, wake, now)

    /** What the machine has not read of what was offered: the front of the next offer. */
    val leftover: Int get() = unread?.remaining() ?: 0

    private val inlet =
        object : Inlet {
            override val bytes: ReadBuffer get() = unread ?: ReadBuffer.EMPTY_BUFFER

            override fun keep(length: Int): ByteSegments {
                val from = unread ?: throw IllegalStateException("keep outside an offer")
                if (length < 0 || length > from.remaining()) throw IllegalArgumentException("keep($length) with ${from.remaining()} unread")
                val copy = memory.allocate(length.bytes)
                copy.write(from, from.position(), length)
                from.position(from.position() + length)
                copy.resetForRead()
                return byteSegmentsOfChunk(copy)
            }

            override fun keep(
                length: Int,
                credit: Credit,
            ): ByteSegments {
                if (known.none { it === credit }) {
                    known.add(credit)
                    credits.add(credit)
                }
                return keep(length)
            }
        }

    /** Offers [fresh] after what was left unread, ending at [mark]. Answers the machine's wish. [fresh] is not given back here. */
    fun offer(
        fresh: ReadBuffer,
        mark: Mark,
        now: Nanos,
    ): Want {
        val before = unread
        if (fresh.hasRemaining()) driven.moves.arrived()
        val joined = memory.allocate(((before?.remaining() ?: 0) + fresh.remaining()).coerceAtLeast(1).bytes)
        if (before != null) joined.write(before)
        joined.write(fresh)
        joined.resetForRead()
        before?.freeNativeMemory()
        left.clear()
        left.add(joined)
        return driven.onBytes(inlet, mark, now)
    }

    /** A turn of output with [room] bytes of room. [puts] answers each body the machine offers to link: taken, or full. */
    fun flush(
        room: Int,
        puts: List<Boolean>,
        now: Nanos,
        starved: Boolean,
    ): Next {
        val out = memory.allocate(maxOf(room, 1).bytes)
        try {
            var put = 0
            val outlet =
                object : Outlet {
                    override val readsStarved: Boolean get() = starved

                    override fun buffer(): WriteBuffer = out

                    override fun cut(mark: Mark) = Unit

                    override fun link(
                        body: ByteSegments,
                        mark: Mark,
                    ): Put {
                        if (!puts.getOrElse(put++) { true }) return Put.Full
                        body.forEachRunInPlace { out.write(it, it.position(), it.remaining()) }
                        body.close()
                        return Put.Taken
                    }
                }
            val next = driven.onFlush(outlet, now)
            if (out.position() > 0) {
                wroteEver += out.position()
                driven.moves.left(wroteEver, wroteEver)
            }
            return next
        } finally {
            out.freeNativeMemory()
        }
    }

    /** How the link ended, once it has: told to the machine, as a pump does. */
    private val endings = ArrayList<Failure>(1)

    val ended get() = endings.firstOrNull()

    /** The pump tells the machine its link ended with [end]. */
    fun end(
        end: Failure,
        now: Nanos,
    ) {
        endings.clear()
        endings.add(end)
        driven.onEnd(end, now)
    }

    /** `run` answers [end], once: the transport is done with this link. */
    fun answer(end: Failure) {
        dispose()
        waiting.removeFirstOrNull()?.resume(end)
    }

    /** Whether the machine has kept something with its [credit]th credit. */
    fun knows(credit: Int): Boolean = credit in credits.indices

    /** A holder let go of [bytes] of what the machine kept with the [credit]th credit; false when it kept no such credit. */
    fun release(
        credit: Int,
        bytes: Long,
    ): Boolean {
        val held = credits.getOrNull(credit) ?: return false
        held.released(bytes.bytes, wake)
        return true
    }

    /** Gives back what the machine did not read. */
    fun dispose() {
        unread?.freeNativeMemory()
        left.clear()
    }
}
