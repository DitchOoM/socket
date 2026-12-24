package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.time.WakeSink

internal enum class PaceState { Free, Holding }

/** How the pacer judged a datagram's due time against the loop's clock; how far ahead it was is [Pacer.aheadNanos]. */
internal sealed interface Due {
    /** Due within the allowance: send it. */
    data object Now : Due

    /** Due later than the allowance, however much later: hold the connection's sending until then. */
    data object Hold : Due
}

/**
 * Whether libquiche stamps send times on the loop's clock, judged once per connection. Never a time limit: a send time
 * on the same clock is pacing however far ahead it is.
 */
internal sealed interface ClockVerdict {
    /** No datagram written yet. */
    data object Unjudged : ClockVerdict

    /** libquiche reads the instant the loop pinned it to: the same clock by construction, so nothing is judged. */
    data object Pinned : ClockVerdict

    /** The first datagram was stamped within the loop's readings around its write. */
    data object Agrees : ClockVerdict

    /** The first datagram was stamped [offsetNanos] off the loop's readings around its write: ahead when positive, behind when negative. */
    class Differs(
        val offsetNanos: Long,
    ) : ClockVerdict
}

private sealed interface Pace {
    data object Free : Pace

    class Holding : Pace {
        var untilNanos = 0L
    }
}

/**
 * The send hold quiche's pacer asks for. A datagram due later than the allowance stops the write and holds the
 * connection's sending until then; that datagram is already written, so it leaves up to one pacing interval early, and
 * no datagram after it does. Whether the times are on the loop's clock at all is the [ClockVerdict] of the connection's
 * first datagram ([judge]). A client's 0-RTT flight is never held ([EarlyFlight]).
 */
@Confined
internal class Pacer(
    private val rule: PacingRule.ByQuiche,
    first: ClockVerdict,
    private val early: EarlyFlight = EarlyFlight(EarlySource.None),
) {
    private val holding = Pace.Holding()
    private var phase: Pace = Pace.Free
    private var ahead = 0L
    private var verdict = first

    /** The connection's clock verdict so far. */
    fun verdict(): ClockVerdict = verdict

    /**
     * Judges the clocks by the connection's first datagram, stamped [departs], written between the loop's readings
     * [before] and [after]. quiche stamps a datagram `max(now, its pacer's release)`, and before any datagram its pacer
     * releases at once (`ReleaseTime::Immediate`; CUBIC and Reno always stamp now), so the first stamp is quiche's own
     * now, read during that write. On one clock it lies between the readings; [CLOCK_TOLERANCE_NANOS] only covers units.
     */
    fun judge(
        departs: DepartsAt,
        before: Nanos,
        after: Nanos,
    ): ClockVerdict {
        verdict =
            when {
                departs.after(before) < -CLOCK_TOLERANCE_NANOS -> ClockVerdict.Differs(departs.after(before))
                departs.after(after) > CLOCK_TOLERANCE_NANOS -> ClockVerdict.Differs(departs.after(after))
                else -> ClockVerdict.Agrees
            }
        return verdict
    }

    /** Whether the connection may write at [now]; a hold due within the allowance is released. */
    fun state(now: Nanos): PaceState =
        when (val p = phase) {
            is Pace.Free -> PaceState.Free
            is Pace.Holding ->
                if (p.untilNanos - now.value > rule.allowanceNanos) {
                    PaceState.Holding
                } else {
                    phase = Pace.Free
                    PaceState.Free
                }
        }

    /** A datagram quiche wants on the wire at [departs] was written at [now]. */
    fun sent(
        departs: DepartsAt,
        now: Nanos,
    ): Due {
        ahead = departs.after(now)
        if (ahead <= rule.allowanceNanos || early.leaving() == Leaving.Yes) return Due.Now
        holding.untilNanos = departs.nanos
        phase = holding
        return Due.Hold
    }

    /** What the connection answers a [ClockVerdict.Differs] with. */
    fun response(): MismatchResponse = rule.mismatch

    /** How far ahead of the loop's clock the datagram of the last [sent] was due; meaningful for [Due.Hold]. */
    fun aheadNanos(): Long = ahead

    /**
     * Offers the hold's time while it lies ahead of [now]; a hold that is due offers nothing, as the next write frees it
     * and a serve that wrote nothing (an ACK held for a reply, say) has its own wake.
     */
    fun offerWake(
        sink: WakeSink,
        now: Nanos,
    ) = when (val p = phase) {
        is Pace.Free -> Unit
        is Pace.Holding -> if (p.untilNanos > now.value) sink.offer(Nanos(p.untilNanos)) else Unit
    }

    companion object {
        /**
         * How far a first stamp may fall outside the loop's readings around its write and still be the loop's clock. The
         * readings bracket quiche's own read, so a stall anywhere in the write widens the bracket, not the error. What is
         * left is units: the Apple and Windows stamp patches scale the host counter to nanoseconds as the runtime does,
         * nanoseconds apart. A millisecond is far above that and far below another clock's error: another origin is hours
         * off, another unit a thousand-fold, an unconverted stamp the whole uptime.
         */
        const val CLOCK_TOLERANCE_NANOS = 1_000_000L
    }
}
