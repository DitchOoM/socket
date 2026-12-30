package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.ACTIVE_PATH_INDEX_SHIFT
import com.ditchoom.quic.quiche.ACTIVE_PATH_PROBES_MASK
import com.ditchoom.quic.quiche.NO_ACTIVE_PATH
import com.ditchoom.transport.network.Patience
import com.ditchoom.transport.network.SilenceLimit
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * When the active path has stopped answering: [expiries] consecutive PTO expiries unanswered over at least [floor]
 * from the first of them, or a run unanswered for [patience] whatever its count. The count decides on slow paths, the
 * floor on fast ones (RFC 9002's PTO cannot fall below quiche's 25 ms max_ack_delay, so fifteen PTOs can be 0.4 s), and
 * the patience on a path whose PTO is still the unsampled 1 s of RFC 9002 §6.2.2. The count says nothing of a client that
 * keeps sending: each ack-eliciting packet restarts the PTO timer (RFC 9002 §6.2.1), so it hardly expires. There the
 * oldest unanswered send decides, once it is [overdue] and [expiries] tries after it went unanswered too, a try being an
 * expiry or a new send [tryApart] from the last one. A client that waits makes no new try, and a path that is back
 * is not called silent before quiche asked it again. [of] builds one; production holds [SHIPPED].
 */
internal class SilenceThreshold private constructor(
    val expiries: Long,
    val floor: Span,
    val patience: Span,
) {
    val floorTime: Duration = floor.nanos.nanoseconds

    /** Of PTO expiries. The patience waits for one more: a client that stopped asking is not told that nobody answers. */
    val expiriesLimit = SilenceLimit(expiries, Duration.ZERO, Patience.WithAnAsk(patience.nanos.nanoseconds))

    /** Of the oldest send without an answer, and [expiries] tries after it. */
    val sendsLimit = SilenceLimit(1L + expiries, Duration.ZERO, Patience.Alone(patience.nanos.nanoseconds))

    /**
     * Of what the peer was sent and has not acknowledged while it is heard: [proofTime] after the first of it. One direction may be only very
     * bad, so this takes twice as long as a path nobody hears.
     */
    val proofLimit = SilenceLimit(1L, Duration.ZERO, Patience.None)

    val proofTime: Duration = (2 * patience.nanos).nanoseconds

    /** Whether a run of [unanswered] expiries, the first [silentFor] ago, means the path stopped answering. */
    fun isMetBy(
        unanswered: Long,
        silentFor: Span,
    ): Boolean {
        if (unanswered < 1) return false
        if (silentFor >= patience) return true
        return unanswered >= expiries && silentFor >= floor
    }

    /**
     * How long ack-eliciting data goes unanswered on a path of [roundTrip] before the path stopped answering:
     * [OVERDUE_ROUND_TRIPS] of them, never under the [floor] nor over the [patience].
     */
    fun overdue(roundTrip: Span): Span =
        when {
            roundTrip.nanos >= patience.nanos / OVERDUE_ROUND_TRIPS -> patience
            roundTrip.nanos <= floor.nanos / OVERDUE_ROUND_TRIPS -> floor
            else -> Span(roundTrip.nanos * OVERDUE_ROUND_TRIPS)
        }

    /**
     * How long an ask counts for nothing with a peer that may hold an acknowledgement for [ackDelay] (RFC 9000 §18.2 allows sixteen seconds): only
     * then, and [LATE_FLOOR] for the way, is it unanswered. Under the [floor] for every peer that acknowledges within a second and a half.
     */
    fun heldFor(ackDelay: Span): Span = Span(ackDelay.nanos + LATE_FLOOR.nanos)

    /** New sends closer than this to the last counted one are one try: a burst says no more than one packet. */
    val tryApart: Span = Span(floor.nanos / (2 * expiries))

    /**
     * Whether ack-eliciting data unanswered for [age], with [tries] unanswered after it, means the path of [roundTrip]
     * stopped answering: overdue with enough tries, or past the patience whatever their count.
     */
    fun isMetByUnansweredSends(
        age: Span,
        tries: Long,
        roundTrip: Span,
    ): Boolean = age >= patience || (tries >= expiries && age >= overdue(roundTrip))

    /**
     * How long the application's data goes unanswered on a path of [roundTrip], by a peer that may hold an acknowledgement
     * for [ackDelay], before another network is worth asking: three PTOs (two expiries, with the variance RFC 9002 §6.2.2
     * assumes before it is known: half a round trip), at least [LATE_FLOOR]. On a slow path that is past [overdue], so nothing is asked early there.
     */
    fun late(
        roundTrip: Span,
        ackDelay: Span,
    ): Span = Span(maxOf(LATE_FLOOR.nanos, roundTrip.nanos * LATE_ROUND_TRIPS + ackDelay.nanos * LATE_PTOS))

    companion object {
        /** An answer is never late before 500 ms: Wi-Fi and mobile answer that late some times an hour. */
        val LATE_FLOOR = Span(500_000_000L)

        /** Three PTOs of a round trip and four variances of half of one each. */
        const val LATE_ROUND_TRIPS = 9L

        const val LATE_PTOS = 3L

        /** An answer ten round trips late is not late but lost: at the floor up to 200 ms, at the patience from 400 ms. */
        const val OVERDUE_ROUND_TRIPS = 10L

        /** Four expiries (Chromium's path-degrading count) over 2 s, or 4 s unanswered; a send unanswered for ten round trips, 2 s to 4 s. */
        val SHIPPED = SilenceThreshold(4L, Span(2_000_000_000L), Span(4_000_000_000L))

        fun of(
            expiries: Long,
            floor: Span,
            patience: Span,
        ): ThresholdOf =
            when {
                expiries < 1 -> ThresholdOf.Invalid(ThresholdProblem.NotEnoughExpiries)
                floor.nanos <= 0L -> ThresholdOf.Invalid(ThresholdProblem.NoTimeFloor)
                patience <= floor -> ThresholdOf.Invalid(ThresholdProblem.PatienceUnderFloor)
                else -> ThresholdOf.Valid(SilenceThreshold(expiries, floor, patience))
            }
    }
}

/** What [SilenceThreshold.of] builds. */
internal sealed interface ThresholdOf {
    class Valid(
        val threshold: SilenceThreshold,
    ) : ThresholdOf

    class Invalid(
        val problem: ThresholdProblem,
    ) : ThresholdOf
}

/** Why a [SilenceThreshold] cannot mean anything. */
internal enum class ThresholdProblem {
    /** Fewer than one expiry: every idle connection would read as silent. */
    NotEnoughExpiries,

    /** No time floor: the count alone, which calls a fast path's blip silence. */
    NoTimeFloor,

    /** A patience at or under the floor, which decides every run before the floor can refuse a blip. */
    PatienceUnderFloor,
}

/** quiche's active path, read without allocating: its index in quiche's path table and its PTO expiries, or none. */
@JvmInline
internal value class ActiveProbes(
    val bits: Long,
) {
    inline fun <R> fold(
        none: () -> R,
        read: (index: Long, probes: Long) -> R,
    ): R = if (bits == NO_ACTIVE_PATH) none() else read(bits ushr ACTIVE_PATH_INDEX_SHIFT, bits and ACTIVE_PATH_PROBES_MASK)
}
