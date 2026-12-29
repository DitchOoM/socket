package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.yield

/**
 * A link's scoped reads: what the [ByteIn] verbs are inlined over. One read at a time has the turn, is lent the link's
 * bytes, and leaves what its block did not read for the next.
 *
 * Each verb starts with a call that does not suspend and, only when that answers "not now", makes one that does: a read
 * whose bytes are there allocates nothing.
 */
@InternalIoApi
abstract class ScopedReads
    @InternalIoApi
    constructor() {
        /** Where a verb of these reads joins small pieces it keeps: the factory [Lent.retain] copies into on this link, its injected one where it has one. */
        open val keepsIn: BufferFactory get() = BufferFactory.managed()

        /** The bytes lent to the read that has the turn. */
        abstract val lent: Lent

        /** What the receive that has the turn decoded. */
        abstract val decoded: Any?

        // The reads made with no turn for the others of the reader's thread. One read at a time, so a plain field; in the reads themselves, not
        // an [InlineRun] beside them: there is one of these for every stream.
        private var calls = 0

        /**
         * One more read begins: whether the others on the caller's thread run before it, for which the verb calls [giveTurn] first. Every read
         * counts, also one whose bytes were held already ([InlineRun]). It holds nothing yet, so a cancellation met there loses nothing.
         */
        fun turnDue(): Boolean {
            if (calls >= InlineRun.LONGEST - 1 || linkOwesTurn()) return true
            calls++
            return false
        }

        suspend fun giveTurn() {
            calls = 0
            passTurn()
        }

        /** Whether the link counts work of its own below a read, and it is time for the others' turn. */
        protected open fun linkOwesTurn(): Boolean = false

        /** The turn itself; a link that counts begins anew with it. */
        protected open suspend fun passTurn() = yield()

        /** Takes the turn and at least [atLeast] bytes: this, with them [lent]; the [Failure] why not; or [isNotNow]. */
        abstract fun takeNow(atLeast: Int): Any

        /**
         * After [takeNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. The answer goes through
         * [landed] before it is used, so a link may hand back what its wait got and leave the landing to the caller: its
         * wait is then one tail call, which has no continuation of its own.
         */
        abstract suspend fun takeWaiting(
            policy: Deadline,
            atLeast: Int,
        ): Any

        /**
         * What the read does with [answer], which [takeWaiting] returned: this, the [Failure], or [isNotNow] when it must wait
         * again. Answers as it was given for a link whose [takeWaiting] answers in full.
         */
        open fun landed(
            answer: Any,
            atLeast: Int,
        ): Any = answer

        /** [takeWaiting] threw [thrown]: the answer to [landed] it as, or it is thrown on. */
        open fun waitThrew(thrown: Throwable): Any = throw thrown

        /** The read's block threw; [readDone] follows. */
        abstract fun blockThrew()

        /** The read's block is done: what it left unread is the next read's. */
        abstract fun readDone()

        /** Takes the turn and one whole frame: this, with its value [decoded]; the [Failure] why not; or [isNotNow]. */
        abstract fun <D> frameNow(
            decoder: D,
            maxFrameBytes: ByteCount,
        ): Any where D : Decoder<*>, D : FrameDetector

        /** After [frameNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. */
        abstract suspend fun <D> frameWaiting(
            decoder: D,
            maxFrameBytes: ByteCount,
            policy: Deadline,
        ): Any where D : Decoder<*>, D : FrameDetector

        /** The receive's block is done: the frame is dropped, and what came after it is the next read's. */
        abstract fun frameDone()

        /** This side closed the link: reads from now answer it, and what is held goes back once no block uses it. */
        @InternalIoApi
        open fun close() = Unit

        fun isNotNow(taken: Any): Boolean = taken === NotNow

        private enum class All { Reachable, PartDropped }

        private var all = All.Reachable

        /** A read of everything to the end failed and let go of the part it held: no later one has everything. */
        internal fun partDropped() {
            all = All.PartDropped
        }

        /** What is read from now on is another direction's, of which nothing was dropped. */
        internal fun allAgain() {
            all = All.Reachable
        }

        /** Whether a read of everything can still have it ([partDropped]). */
        internal fun hasAll(): Boolean = all == All.Reachable
    }

/** [receive] was given a decoder whose `peekFrameSize` cannot tell where a frame ends in a stream. */
class DecoderFindsNoFrames internal constructor() : IllegalStateException()
