@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** Whether a route counts as silent before enough asks went unanswered, because the first of them is old. */
@EngineApi
sealed interface Patience {
    /** It does not: only asks count, so a process that was stopped finds no silence when it goes on. */
    data object None : Patience

    /** It does with the next ask that is [limit] or more after the first. */
    @Value
    class WithAnAsk(
        val limit: Duration,
    ) : Patience

    /** It does [limit] after the first ask, whether or not anything was asked since. */
    @Value
    class Alone(
        val limit: Duration,
    ) : Patience
}

/** How much a protocol asks of a route before it calls it silent: [asks] unanswered ones, the last of them with [lastAsk] for its answer, or [patience]. */
@EngineApi
class SilenceLimit(
    internal val asks: Long,
    internal val lastAsk: Duration,
    internal val patience: Patience,
)

/** When a route counts as silent if nothing is heard on it before. */
@EngineApi
@JvmInline
value class SilentAt internal constructor(
    @PublishedApi internal val raw: Long,
) {
    inline fun <R> fold(
        notYet: () -> R,
        at: (Nanos) -> R,
    ): R = if (raw == NOT_YET) notYet() else at(Nanos(raw))

    /** Whether the route is silent at [now]. */
    fun isBy(now: Nanos): Boolean = raw != NOT_YET && raw <= now.raw

    @PublishedApi
    internal companion object {
        const val NOT_YET = Long.MAX_VALUE
    }
}

/** When a route was first asked what it has not answered. */
@EngineApi
@JvmInline
value class AskedAt internal constructor(
    @PublishedApi internal val raw: Long,
) {
    inline fun <R> fold(
        nothingOpen: () -> R,
        at: (Nanos) -> R,
    ): R = if (raw == NEVER) nothingOpen() else at(Nanos(raw))

    @PublishedApi
    internal companion object {
        const val NEVER = Long.MIN_VALUE
    }
}

/**
 * What one route was asked and has not answered, and whether that is a silence. An ask is whatever needs an answer by the protocol's own
 * rules: a check, a probe, a loss timer that ran out, data. The protocol asks, and says so ([asked]); it says when the route is heard on, and
 * when what was asked says nothing any more ([forget]). It is told the time and keeps no clock, and allocates nothing after it is made.
 */
@EngineApi
class RouteSilence(
    private val limit: SilenceLimit,
) {
    private sealed interface Run {
        data object None : Run

        /** The route's own object, filled in place. */
        class Open : Run {
            var first = Nanos(0)
            var latest = Nanos(0)

            /** When the ask came that made them enough; read once [count] says so. */
            var enough = Nanos(0)
            var count = 0L
        }
    }

    private val open = Run.Open()
    private var run: Run = Run.None

    /** How many asks nobody has answered. */
    val unanswered: Long
        get() =
            when (val now = run) {
                is Run.None -> 0L
                is Run.Open -> now.count
            }

    /** When the first of the asks nobody has answered was made. */
    val since: AskedAt
        get() =
            when (val now = run) {
                is Run.None -> AskedAt(AskedAt.NEVER)
                is Run.Open -> AskedAt(now.first.raw)
            }

    /** The route was asked at [now], or [times] at once. */
    fun asked(
        now: Nanos,
        times: Long = 1L,
    ) {
        if (run is Run.None) {
            open.first = now
            open.count = 0L
            run = open
        }
        if (open.count < limit.asks && open.count + times >= limit.asks) open.enough = now
        open.count += times
        open.latest = now
    }

    /** The route was heard on, another one is meant from now on, or nobody was there to hear an answer: what was asked counts no more. */
    fun forget() {
        run = Run.None
    }

    /** When the route counts as silent: not before [floor] after the first ask, which a protocol may measure by the route's round trip. */
    fun silentAt(floor: Duration): SilentAt {
        val r =
            when (val now = run) {
                is Run.None -> return SilentAt(SilentAt.NOT_YET)
                is Run.Open -> now
            }
        val byAsks =
            if (r.count < limit.asks) {
                SilentAt.NOT_YET
            } else {
                maxOf(r.first.after(floor).raw, r.enough.after(limit.lastAsk).raw)
            }
        val byPatience =
            when (val p = limit.patience) {
                is Patience.None -> SilentAt.NOT_YET
                is Patience.WithAnAsk -> if (r.latest.raw >= r.first.after(p.limit).raw) r.latest.raw else SilentAt.NOT_YET
                is Patience.Alone -> r.first.after(p.limit).raw
            }
        return SilentAt(minOf(byAsks, byPatience))
    }
}
