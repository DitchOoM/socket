package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.path.ASK_AGAIN_NANOS
import com.ditchoom.quic.quiche.core.time.WakeSink

/** Whether the probes a report asks for leave in this turn. */
internal enum class Probes { Leave, Wait }

/**
 * How often reports of the system's have the carrying path probed: the first one at once, each further one a first wait after the last at the
 * soonest, as the questions about a path under test ([com.ditchoom.quic.quiche.core.path.Pace.reported]). A report that comes sooner is owed
 * and not dropped, as the last probes may have been lost a moment before the path carried again; however many come, one is owed.
 */
@Confined
internal class ReportProbes {
    private sealed interface Next {
        /** No report came yet. */
        data object AtOnce : Next

        /** A report's probes leave at once from [from] on. */
        class Free(
            val from: Nanos,
        ) : Next

        /** A report came too soon: its probes leave at [due]. */
        class Owed(
            val due: Nanos,
        ) : Next
    }

    private var next: Next = Next.AtOnce

    /** The system said something at [now]. */
    fun reported(now: Nanos): Probes =
        when (val was = next) {
            is Next.AtOnce -> leave(now)
            is Next.Free -> if (now < was.from) Probes.Wait.also { next = Next.Owed(was.from) } else leave(now)
            is Next.Owed -> due(now)
        }

    /** Each serve at [now]: what is owed leaves once it is due. */
    fun due(now: Nanos): Probes =
        when (val was = next) {
            is Next.AtOnce, is Next.Free -> Probes.Wait
            is Next.Owed -> if (now < was.due) Probes.Wait else leave(now)
        }

    fun offerWake(sink: WakeSink) =
        when (val was = next) {
            is Next.AtOnce, is Next.Free -> Unit
            is Next.Owed -> sink.offer(was.due)
        }

    private fun leave(now: Nanos): Probes {
        next = Next.Free(now + ASK_AGAIN_NANOS)
        return Probes.Leave
    }
}
