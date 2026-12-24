package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner

/** Where a feed stands with the probes it sends into a silent path for the platform's news. */
@SingleOwner(owner = "edge/NewsProbe.kt")
internal sealed interface NewsPace {
    /** The next news is probed for at once. */
    data object Ready : NewsPace

    /** Probed for: news before [until] waits for it. */
    class Resting(
        val until: Nanos,
    ) : NewsPace

    /** News came while it rested: one probe for all of it at [at]. */
    class Owed(
        val at: Nanos,
    ) : NewsPace
}

/** Whether a silent path is probed now. */
internal enum class NewsAsks { Probe, Nothing }

/**
 * A platform says something of its network just before, or as, a dead path carries again (0.16 s before, on a phone's mobile
 * network), often without naming another state: a silent path is worth one probe at each such news, as quiche's own next
 * one may be many seconds away. At most one each [NEWS_PROBE_APART_NANOS]; what comes meanwhile is probed for once, at that time.
 * The feed's coroutine only.
 */
@CallerSide
internal class NewsProbe(
    private val timer: FeedTimer,
) {
    private var pace: NewsPace = NewsPace.Ready

    /** When the probe owed falls due. */
    fun dueAt(): DueAt<NewsPace> =
        when (val now = pace) {
            is NewsPace.Ready, is NewsPace.Resting -> DueAt.Never
            is NewsPace.Owed -> DueAt.Time(now, now.at)
        }

    /** The platform said something while the path is silent. */
    fun news(): NewsAsks =
        when (val was = pace) {
            is NewsPace.Ready -> probed()
            is NewsPace.Resting ->
                if (timer.now() < was.until) {
                    pace = NewsPace.Owed(was.until)
                    NewsAsks.Nothing
                } else {
                    probed()
                }
            is NewsPace.Owed -> NewsAsks.Nothing
        }

    /** The wake [armed] set fell due; one of a state no longer standing asks nothing. */
    fun due(armed: NewsPace): NewsAsks = if (armed === pace) probed() else NewsAsks.Nothing

    /** The path answers: nothing is owed for what was said of it while it was silent. */
    fun answered() {
        when (val was = pace) {
            is NewsPace.Ready, is NewsPace.Resting -> Unit
            is NewsPace.Owed -> pace = NewsPace.Resting(was.at)
        }
    }

    private fun probed(): NewsAsks {
        pace = NewsPace.Resting(timer.now() + NEWS_PROBE_APART_NANOS)
        return NewsAsks.Probe
    }
}

/** The least time between two probes for the platform's news: 2 s. */
internal const val NEWS_PROBE_APART_NANOS = 2_000_000_000L
