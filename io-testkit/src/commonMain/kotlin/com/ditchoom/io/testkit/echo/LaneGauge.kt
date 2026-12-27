package com.ditchoom.io.testkit.echo

import com.ditchoom.outcome.Value
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * What one lane's echo loop has done so far, as a single immutable value: the counts a screen shows
 * and the two clock readings its "ago" figures are taken from.
 *
 * [failed] is an exchange that threw or whose write the stream would not take; an echo that came
 * back after its deadline is [late], not failed, and an echo that never comes back is not counted
 * here at all (it is still owed, and [EchoLedger] keeps it).
 */
@Value
public class LaneReading internal constructor(
    val ok: Int = 0,
    val late: Int = 0,
    val failed: Int = 0,
    /** The round trip of the most recent reply, on time or late; null until one arrives. */
    val lastRoundTrip: Duration? = null,
    /** When that reply arrived, on the walk's clock; null until one does. */
    val lastAnsweredAt: Duration? = null,
) {
    /**
     * The one status line, taken at [now]: `ok 27601 late 542 fail 0 | rtt 76 ms | answered 0.3 s ago`.
     * Before any reply it says so, rather than printing a zero that reads as a fast answer.
     */
    public fun line(now: Duration): String {
        val rtt = lastRoundTrip?.let { "rtt ${it.inWholeMilliseconds} ms" } ?: "rtt -"
        val answered = lastAnsweredAt?.let { "answered ${ago(now - it)} ago" } ?: "no echo answered yet"
        return "ok $ok late $late fail $failed | $rtt | $answered"
    }
}

/** A span as a figure a glance reads: tenths of a second under a minute, then minutes and seconds, then hours. */
public fun ago(span: Duration): String {
    val ms = maxOf(span.inWholeMilliseconds, 0L)
    return when {
        ms < 60_000 -> "${ms / 1000}.${(ms % 1000) / 100} s"
        ms < 3_600_000 -> "${ms / 60_000} min ${(ms % 60_000) / 1000} s"
        else -> "${ms / 3_600_000} h ${(ms % 3_600_000) / 60_000} min"
    }
}

/**
 * Live counters for one lane, written by that lane's loop and read from anywhere (a UI thread).
 *
 * One writer, many readers: the loop is one coroutine, so a write is a read-modify-publish of an
 * immutable [LaneReading] through a volatile reference, and a reader always sees one whole reading,
 * never counts from two different moments. Costs one small allocation per reply, a few a second.
 */
public class LaneGauge {
    @Volatile private var current: LaneReading = LaneReading()

    public fun read(): LaneReading = current

    /** The loop read [outcomes] from the stream at [at]. */
    public fun answered(
        outcomes: List<EchoOutcome>,
        at: Duration,
    ) {
        if (outcomes.isEmpty()) return
        val before = current
        var ok = before.ok
        var late = before.late
        for (outcome in outcomes) {
            when (outcome) {
                is EchoOutcome.OnTime -> ok++
                is EchoOutcome.Late -> late++
            }
        }
        current = LaneReading(ok = ok, late = late, failed = before.failed, lastRoundTrip = outcomes.last().roundTrip, lastAnsweredAt = at)
    }

    /** An exchange threw, or its write timed out. */
    public fun failed() {
        val before = current
        current = LaneReading(before.ok, before.late, before.failed + 1, before.lastRoundTrip, before.lastAnsweredAt)
    }
}
