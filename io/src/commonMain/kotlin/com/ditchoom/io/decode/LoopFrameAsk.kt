@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.io.decode

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.sansio.Clock
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException

/**
 * A `receive`'s frame, as a connection's own thread may decode it while the read is parked: the reader [arm]s the ask before
 * it waits and lets go ([disarm]) when the wait returned; the thread that reads the bytes [offer]s them while it is armed, and
 * the reader finds the [answer] once it resumed (the park and the resume order the two). One reader at a time, and one ask a
 * link, made by its first receive: nothing is made per frame.
 *
 * One frame an arming: the first [offer] that decodes ends the offering until the next [arm], so a later chunk read before the reader
 * resumed cannot replace the answer with a frame of its own (of the same size, it would pass the reader's size check). [disarm] waits
 * out an offer in flight (a decode the policy keeps within its turn budget), so nothing the offering thread writes outlives the wait.
 *
 * [offer] decodes only a frame that is whole at the start of the bytes and that [DecodePolicy.place] puts on the thread that
 * offers; the position of the bytes is left where it was, so the reader's frame logic sees the same bytes it would have seen,
 * and takes the value instead of decoding.
 */
@InternalIoApi
class LoopFrameAsk(
    private val policy: DecodePolicy = DecodePolicy.Measured,
    private val clock: Clock = MonotonicClock,
) {
    /** What the offering thread did for the parked read. */
    enum class Answer { None, Decoded, Rejected }

    /** [IDLE] -> [ARMED] (reader) -> [OFFERING] -> [ANSWERED] (offering thread) -> [IDLE] (reader's disarm). */
    private val state = AtomicInt(IDLE)

    val armed: Boolean get() = state.load() == ARMED
    private var decoder: Decoder<*>? = null
    private var framing: FrameDetector? = null
    private var bound = 0
    private val look = FrameLook()

    var answer = Answer.None
        private set

    /** The bytes of the frame [answer] speaks of. */
    var frameBytes = 0
        private set
    private var value: Any? = null
    private var failure: Exception? = null

    /** How many decodes took longer than their class said (see [DecodePolicy.overran]); counted on the offering thread. */
    var overruns = 0L
        private set

    /**
     * The decoder whose last [STRIKES_TO_DEMOTE] decodes in a row overran their class's estimate ([DecodePolicy.overran]): from then on its frames are the
     * reader's, on this link, so a codec that held the loop's turn once does not do it again. Written and read on the offering
     * thread.
     */
    @Volatile
    private var demoted: Decoder<*>? = null

    private var strikes = 0

    /** How many decoders this link has stopped placing on the offering thread. */
    var demotions = 0L
        private set

    /** How many frames the offering thread decoded. */
    var decodedHere = 0L
        private set

    fun arm(
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ) {
        this.decoder = decoder
        this.framing = framing
        this.bound = bound
        answer = Answer.None
        value = null
        failure = null
        state.store(ARMED)
    }

    /** The wait ended, and what the reader took of the [answer] is taken: one it did not (a cancelled wait) is let go. */
    fun disarm() {
        // Take the ask away from the offering thread: ARMED -> IDLE shuts it out at once; an offer in flight (a decode the policy keeps
        // within a turn's budget) is waited out, and one already answered has nothing more to do.
        while (true) {
            val seen = state.load()
            if (seen == OFFERING) continue
            if (seen != ARMED || state.compareAndSet(ARMED, IDLE)) break
        }
        decoder = null
        framing = null
        answer = Answer.None
        value = null
        failure = null
        state.store(IDLE)
    }

    /**
     * The offering thread's: the frame at the start of [bytes], when it is whole and goes here, is decoded; [bytes] is left as it
     * was. Whether the reader has an answer.
     */
    fun offer(bytes: ReadBuffer): Boolean {
        if (!state.compareAndSet(ARMED, OFFERING)) return false
        var answered = false
        try {
            answered = decodeHere(bytes)
        } finally {
            state.store(if (answered) ANSWERED else ARMED)
        }
        return answered
    }

    private fun decodeHere(bytes: ReadBuffer): Boolean {
        val decoder = decoder ?: return false
        val framing = framing ?: return false
        val total = look.wholeBytes(bytes, framing, bound)
        if (total < 0) return false
        if (decoder === demoted) return false
        if (policy.place(decoder, total) != DecodePlace.Loop) return false
        val start = bytes.position()
        val limit = bytes.limit()
        bytes.setLimit(start + total)
        val began = clock.now().raw
        try {
            value = decoder.decode(bytes, DecodeContext.Empty)
            answer = Answer.Decoded
        } catch (thrown: Exception) {
            if (thrown is CancellationException) throw thrown
            failure = thrown
            answer = Answer.Rejected
        } finally {
            bytes.setLimit(limit)
            bytes.position(start)
        }
        val took = clock.now().raw - began
        if (policy.overran(decoder.decodeCost(), total, took)) {
            overruns++
            // One slow decode is a cold class or a descheduled thread; a run of them is the codec's.
            if (++strikes >= STRIKES_TO_DEMOTE && decoder !== demoted) {
                demotions++
                demoted = decoder
            }
        } else {
            strikes = 0
        }
        decodedHere++
        frameBytes = total
        return true
    }

    /** The reader's: the value [offer] decoded, handed over once. */
    fun takeValue(): Any? {
        val taken = value
        value = null
        answer = Answer.None
        return taken
    }

    /** The reader's: what the decoder threw in [offer], handed over once. */
    fun takeFailure(): Exception {
        val taken = failure ?: error("a rejected answer has its failure")
        failure = null
        answer = Answer.None
        return taken
    }

    private companion object {
        /** Decodes in a row that overran their class's estimate before the decoder is the reader's. */
        const val STRIKES_TO_DEMOTE = 3

        const val IDLE = 0
        const val ARMED = 1
        const val OFFERING = 2
        const val ANSWERED = 3
    }
}
