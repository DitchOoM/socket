package com.ditchoom.testkit.trace

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * The byte budget a walk may spend on its replay traces, derived from the run's own duration and
 * echo cadence rather than fixed: a constant sized for one cadence is silently wrong for every
 * other, and the tail of a multi-day run is exactly where the handoff worth replaying lands.
 *
 * Multiplied by the walk's lanes, each of which runs its own echo loop for the whole run; doubled
 * for the events that do not scale with the echo loop (path changes, reconnects, heartbeats);
 * floored so a short run still has room to record something; and capped so a reconnect storm still
 * cannot fill the device, which is what a budget is for.
 */
@Value
public class TraceBudget(
    val bytes: ByteCount,
    val plannedExchanges: Long,
    val lanes: Int,
) {
    /** The log line, in the grammar the walk logs are grepped for. [plannedExchanges] counts every lane's. */
    public val line: String get() = "TRACE-BUDGET mb=${bytes.inWholeMiB} plannedExchanges=$plannedExchanges lanes=$lanes"

    public companion object {
        /**
         * Bytes of v1 trace one echo exchange produces at a 250 ms cadence, measured on device:
         * 574 on a Samsung SM-F956U1 (275,722 bytes over 480 exchanges) and 559 on an iPhone 16
         * Pro Max (201,379,680 bytes over 25 h).
         */
        public const val BYTES_PER_EXCHANGE: Long = 574L
        public const val FLOOR_MB: Long = 512L
        public const val CEILING_MB: Long = 4_096L

        public fun forWalk(
            minutes: Int,
            echoInterval: Duration,
            lanes: Int,
        ): TraceBudget {
            val plannedExchanges = minutes.toLong() * 60_000L / echoInterval.inWholeMilliseconds * lanes
            val bytes = (plannedExchanges * BYTES_PER_EXCHANGE * 2).bytes
            val bounded = bytes.coerceAtLeast(FLOOR_MB.MiB).coerceAtMost(CEILING_MB.MiB)
            return TraceBudget(bytes = bounded, plannedExchanges = plannedExchanges, lanes = lanes)
        }
    }
}
