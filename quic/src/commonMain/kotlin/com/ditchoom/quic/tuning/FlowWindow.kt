package com.ditchoom.quic.tuning

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * A receive window ceiling: a size above zero. A window of nothing could never grow, so there is no such value: [of] answers
 * [Made.NotPositive] for it.
 */
@JvmInline
value class FlowWindow private constructor(
    /** The window, above zero. */
    val size: ByteCount,
) {
    /** What [of] made: the window, or the refusal of a size that is none. */
    sealed interface Made {
        /** [window] is the window asked for. */
        @Value
        class Ok(
            val window: FlowWindow,
        ) : Made

        /** The size was zero or below; [given] is what was asked for. */
        @Value
        class NotPositive(
            val given: ByteCount,
        ) : Made
    }

    companion object {
        /** The window of [size], or [Made.NotPositive]. */
        fun of(size: ByteCount): Made = if (size > ByteCount.ZERO) Made.Ok(FlowWindow(size)) else Made.NotPositive(size)

        internal fun fixed(size: ByteCount): FlowWindow = FlowWindow(size)
    }
}
