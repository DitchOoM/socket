package com.ditchoom.io.decode

import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.Volatile

/**
 * The one rule by which a link, TCP's or a QUIC connection's, takes a decoder back from the loop: [DecodePolicy.place] says where a
 * frame goes by its size and its class, and a decoder whose last [STRIKES_TO_DEMOTE] loop decodes in a row each overran their class's
 * estimate ([DecodePolicy.overran]) is the reader's from then on, on this link. One slow decode is a cold class or a descheduled
 * thread; a run of them is the codec's. A good decode clears the run.
 *
 * Written and read by the thread that decodes on the loop, one at a time on a link; [demoted] is read by no other.
 */
@InternalIoApi
class DecodeDemotions {
    @Volatile
    private var demoted: Any = Nobody

    private var strikes = 0

    /** How many decodes took longer than their class said, on this link. */
    var overruns = 0L
        private set

    /** How many decoders this link has stopped placing on the loop. */
    var demotions = 0L
        private set

    /** Where [decoder] decodes a frame of [frameBytes] on this link: [policy]'s answer, unless the decoder has been taken back. */
    fun place(
        policy: DecodePolicy,
        decoder: Decoder<*>,
        frameBytes: Int,
    ): DecodePlace = if (decoder === demoted) DecodePlace.Worker else policy.place(decoder, frameBytes)

    /**
     * Records a loop decode of [frameBytes] that took [tookNanos]. Whether it overran its class's estimate, so the caller can keep
     * its own evidence of it; the third overrun in a row demotes [decoder].
     */
    fun settle(
        policy: DecodePolicy,
        decoder: Decoder<*>,
        frameBytes: Int,
        tookNanos: Long,
    ): Boolean {
        if (!policy.overran(decoder.decodeCost(), frameBytes, tookNanos)) {
            strikes = 0
            return false
        }
        overruns++
        if (++strikes >= STRIKES_TO_DEMOTE && decoder !== demoted) {
            demotions++
            demoted = decoder
        }
        return true
    }

    private object Nobody

    companion object {
        /** Decodes in a row that overran their class's estimate before the decoder is the reader's. */
        const val STRIKES_TO_DEMOTE = 3
    }
}
