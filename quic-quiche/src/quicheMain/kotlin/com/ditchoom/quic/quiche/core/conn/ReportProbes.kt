package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos

/** Whether the probes a report asks for leave in this turn. */
internal enum class Probes { Leave, Wait }

/**
 * When a report of the system's next has the carrying path probed: the first one at once, each further one a first wait after the last at the
 * soonest, as the questions about a path under test ([com.ditchoom.quic.quiche.core.path.Pace.reported]). A report that comes sooner is owed
 * and not dropped, as the last probes may have been lost a moment before the path carried again; however many come, one is owed.
 *
 * A place in [NetworkWatch], which takes the steps, and no object of each connection's: most never hear a report, and share [AtOnce].
 */
internal sealed interface ReportProbes {
    /** No report came yet. */
    data object AtOnce : ReportProbes

    /** A report's probes leave at once from [from] on. */
    class Free(
        val from: Nanos,
    ) : ReportProbes

    /** A report came too soon: its probes leave at [due]. */
    class Owed(
        val due: Nanos,
    ) : ReportProbes
}
