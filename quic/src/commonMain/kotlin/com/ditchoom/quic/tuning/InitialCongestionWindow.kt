package com.ditchoom.quic.tuning

import com.ditchoom.outcome.Value

/** The congestion window a connection starts with. */
sealed interface InitialCongestionWindow {
    /** The QUIC engine's own initial window. */
    data object EngineDefault : InitialCongestionWindow

    /** A window of [packets] full-sized packets. [packets] is positive: [of] refuses any other. */
    @Value
    class Packets private constructor(
        val packets: Long,
    ) : InitialCongestionWindow {
        /** What [of] made: the window, or the refusal of a count that is not positive. */
        sealed interface Made {
            /** [window] is the window asked for. */
            @Value
            class Ok(
                val window: Packets,
            ) : Made

            /** The count was zero or below; [given] is what was asked for. [EngineDefault] is the engine's own window. */
            @Value
            class NotPositive(
                val given: Long,
            ) : Made
        }

        companion object {
            /** The window of [packets], or [Made.NotPositive]. */
            fun of(packets: Long): Made = if (packets > 0) Made.Ok(Packets(packets)) else Made.NotPositive(packets)

            internal fun fixed(packets: Long): Packets = Packets(packets)
        }
    }
}
