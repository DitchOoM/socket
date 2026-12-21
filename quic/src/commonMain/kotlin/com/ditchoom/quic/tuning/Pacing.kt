package com.ditchoom.quic.tuning

import com.ditchoom.outcome.Value

/** Send pacing configuration. Exhaustive — `when` requires handling all cases. */
sealed interface Pacing {
    /** Pacing disabled — packets sent as fast as the congestion window allows. */
    data object Disabled : Pacing

    /** Pacing enabled with no explicit rate limit (quiche default). */
    data object Unlimited : Pacing

    /** Pacing enabled with an explicit maximum rate. */
    @Value
    class Limited private constructor(
        /** Maximum send rate in bytes per second. */
        val maxBytesPerSec: Long,
    ) : Pacing {
        /** What [of] made: the limit, or the refusal of a rate that is not positive. */
        sealed interface Made {
            /** [pacing] is the limit asked for. */
            @Value
            class Ok(
                val pacing: Limited,
            ) : Made

            /** The rate was zero or below; [given] is what was asked for. [Disabled] sends without pacing. */
            @Value
            class NotPositive(
                val given: Long,
            ) : Made
        }

        companion object {
            /** The limit of [maxBytesPerSec], or [Made.NotPositive]. */
            fun of(maxBytesPerSec: Long): Made =
                if (maxBytesPerSec >
                    0
                ) {
                    Made.Ok(Limited(maxBytesPerSec))
                } else {
                    Made.NotPositive(maxBytesPerSec)
                }
        }
    }
}
