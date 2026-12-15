package com.ditchoom.io.decode

import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.Volatile

/**
 * The one rule by which a link, TCP's or a QUIC connection's, takes a decoder back from the loop: [DecodePolicy.place] says where a
 * frame goes by its size and its class, and a decoder whose last [STRIKES_TO_DEMOTE] loop decodes in a row each overran their class's
 * estimate ([DecodePolicy.overran]) is the reader's. One slow decode is a cold class or a descheduled thread; a run of them is the
 * codec's, or a cold start's. A good decode clears the run.
 *
 * A demotion expires. After [FIRST_REPROBE_FRAMES] frames on the reader, one frame is placed on the loop again (a probe). A good probe
 * restores the decoder; an overrunning one keeps it with the reader and doubles the wait, up to [MAX_REPROBE_FRAMES]. The numbers: a
 * frame on the reader pays one hop, 8 to 25 us (docs/perf-log.md, the loop-to-reader hop measurements); an overrun stalls the loop for
 * the decode's time, 20 us at the floor and about a millisecond for a cold class on a slow device. 64 hops cost about a millisecond, so
 * a probe every 64 frames risks no more than the wait cost; after each failure the wait doubles, and at 4096 frames a decoder that
 * never recovers costs one overrun (1 ms) per 4096 frames, 0.25 us a frame against the 15 us a frame its hops cost.
 *
 * Written and read by the thread that decodes on the loop, one at a time on a link; nothing here allocates.
 */
@InternalIoApi
class DecodeDemotions {
    @Volatile
    private var demoted: Any = Nobody

    private var strikes = 0

    /** Frames asked about since the decoder was taken back (or since the last probe). */
    private var sinceDemotion = 0

    /** Frames on the reader before the next probe. */
    private var wait = FIRST_REPROBE_FRAMES

    /** The frame just placed on the loop is a probe of the demoted decoder. */
    private var probing = false

    /** How many decodes took longer than their class said, on this link. */
    var overruns = 0L
        private set

    /** How many decoders this link has stopped placing on the loop (a failed probe is not another demotion). */
    var demotions = 0L
        private set

    /** How many frames of a demoted decoder were placed on the loop again to see whether it had recovered. */
    var reprobes = 0L
        private set

    /** How many demoted decoders a good probe gave back to the loop. */
    var restored = 0L
        private set

    /** Where [decoder] decodes a frame of [frameBytes] on this link: [policy]'s answer, unless the decoder has been taken back. */
    fun place(
        policy: DecodePolicy,
        decoder: Decoder<*>,
        frameBytes: Int,
    ): DecodePlace {
        if (decoder !== demoted) return policy.place(decoder, frameBytes)
        // A probe that was placed but never settled (the decode did not happen) is not a probe any more.
        probing = false
        if (++sinceDemotion < wait) return DecodePlace.Worker
        if (policy.place(decoder, frameBytes) != DecodePlace.Loop) return DecodePlace.Worker
        sinceDemotion = 0
        probing = true
        reprobes++
        return DecodePlace.Loop
    }

    /**
     * Records a loop decode of [frameBytes] that took [tookNanos]. Whether it overran its class's estimate, so the caller can keep
     * its own evidence of it; the third overrun in a row demotes [decoder], a good probe restores it and an overrunning one doubles the
     * wait before the next.
     */
    fun settle(
        policy: DecodePolicy,
        decoder: Decoder<*>,
        frameBytes: Int,
        tookNanos: Long,
    ): Boolean {
        val overran = policy.overran(decoder.decodeCost(), frameBytes, tookNanos)
        if (probing && decoder === demoted) {
            probing = false
            if (overran) {
                overruns++
                wait = if (wait >= MAX_REPROBE_FRAMES / 2) MAX_REPROBE_FRAMES else wait * 2
            } else {
                demoted = Nobody
                strikes = 0
                wait = FIRST_REPROBE_FRAMES
                restored++
            }
            return overran
        }
        if (!overran) {
            strikes = 0
            return false
        }
        overruns++
        if (++strikes >= STRIKES_TO_DEMOTE && decoder !== demoted) {
            demotions++
            demoted = decoder
            sinceDemotion = 0
            wait = FIRST_REPROBE_FRAMES
        }
        return true
    }

    private object Nobody

    companion object {
        /** Decodes in a row that overran their class's estimate before the decoder is the reader's. */
        const val STRIKES_TO_DEMOTE = 3

        /** Frames a demoted decoder spends on the reader before its first probe. */
        const val FIRST_REPROBE_FRAMES = 64

        /** The most frames between two probes of a decoder that keeps failing them. */
        const val MAX_REPROBE_FRAMES = 4096
    }
}
