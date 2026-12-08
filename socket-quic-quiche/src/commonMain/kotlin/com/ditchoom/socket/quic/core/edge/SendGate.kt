@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** What [SendChunks.enter] found: the side is inside, or the queue is closed and the side must not touch it. */
internal enum class GateEntry { In, Closed }

/** What a side leaving, or the close, owes: nothing, or freeing the queue's chunks, which falls to exactly one of them. */
internal enum class GateExit { Stay, FreeNow }

/** Whether the loop took the open chunk from the sender, or the sender has it or added to it. */
internal enum class OpenChunk { Retired, Senders }

/** [SendGate.enter]'s answer: the sender also learns that the loop [retired][SendGate.retire] the chunk it had open. */
internal enum class GateOpening { In, InAfterRetired, Closed }

/**
 * Who is inside a stream's send queue, its sender, the loop, or both, and whether it closed: one word of the queue's
 * [words], changed by compare-and-set. It also says whether the stream's feed is handed to the loop, and whether the
 * loop took the sender's open chunk. Lock-free.
 */
@JvmInline
internal value class SendGate(
    private val words: AtomicLongArray,
) {
    fun word(): Long = words.loadAt(WORD)

    fun enter(side: Long): GateOpening {
        while (true) {
            val now = words.loadAt(WORD)
            if ((now and CLOSED) != 0L) return GateOpening.Closed
            val entered = if (side == SENDER) ((now or side) and RETIRED.inv()) + SENDS else now or side
            if (!words.compareAndSetAt(WORD, now, entered)) continue
            return if ((entered and RETIRED) != (now and RETIRED)) GateOpening.InAfterRetired else GateOpening.In
        }
    }

    fun leave(side: Long): GateExit {
        while (true) {
            val now = words.loadAt(WORD)
            val left = now and side.inv()
            val owes = (left and CLOSED) != 0L && (left and INSIDE) == 0L
            if (words.compareAndSetAt(WORD, now, if (owes) left or FREED else left)) return if (owes) GateExit.FreeNow else GateExit.Stay
        }
    }

    fun close(): GateExit {
        while (true) {
            val now = words.loadAt(WORD)
            if ((now and CLOSED) != 0L) return GateExit.Stay
            val owes = (now and INSIDE) == 0L
            if (words.compareAndSetAt(WORD, now, if (owes) now or CLOSED or FREED else now or CLOSED)) {
                return if (owes) GateExit.FreeNow else GateExit.Stay
            }
        }
    }

    /**
     * Loop: takes the open chunk, while it [isStill] open and all sent, from a sender not inside, which finds none open
     * when it enters again. The word counts the sender's entries, so one that came and went since it was read fails the move.
     */
    inline fun retire(isStill: () -> Boolean): OpenChunk {
        while (true) {
            val now = word()
            if ((now and SENDER) != 0L || !isStill()) return OpenChunk.Senders
            if (retired(now)) return OpenChunk.Retired
        }
    }

    fun retired(now: Long): Boolean = words.compareAndSetAt(WORD, now, now or RETIRED)

    /** Moves the stream's feed from idle to scheduled: [StateMove.Moved] when this call did, so it hands the feed to the loop. */
    fun scheduleFeed(): StateMove {
        while (true) {
            val now = words.loadAt(WORD)
            if ((now and FEED) != 0L) return StateMove.Stayed
            if (words.compareAndSetAt(WORD, now, now or FEED)) return StateMove.Moved
        }
    }

    /** The loop picked the feed up: a later send schedules it again. */
    fun feedIdle() {
        while (true) {
            val now = words.loadAt(WORD)
            if (words.compareAndSetAt(WORD, now, now and FEED.inv())) return
        }
    }

    /** Whether the feed is scheduled now, read for a failure's report only. */
    fun feedNow(): String = if ((words.loadAt(WORD) and FEED) != 0L) "scheduled" else "idle"

    companion object {
        /** The word's place. */
        const val WORD = 5

        const val SENDER = 1L
        const val LOOP = 2L
        private const val INSIDE = SENDER or LOOP
        private const val CLOSED = 4L
        private const val FREED = 8L

        /** The stream's feed is handed to the loop and not yet picked up. */
        private const val FEED = 16L

        /** The loop retired the open chunk, and the sender has not entered since. */
        private const val RETIRED = 32L

        /** The count of the sender's entries, above the bits. */
        private const val SENDS = 64L
    }
}
