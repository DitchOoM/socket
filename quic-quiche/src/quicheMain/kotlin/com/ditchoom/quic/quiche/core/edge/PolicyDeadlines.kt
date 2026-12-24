@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** How long each read or write under [policy] may wait. */
internal fun deadlineOf(policy: Deadline): Duration = policy.toDuration()

/** The end of one sending call's waits, for its turn and for room, however many they are: one bound, counted from the call's first step. */
internal sealed interface CallEnd {
    data object Never : CallEnd

    class At(
        val end: Nanos,
    ) : CallEnd

    companion object {
        fun of(
            policy: Deadline,
            clocks: Clocks,
        ): CallEnd = if (deadlineOf(policy).isInfinite()) Never else At(clocks.monotonic.now().after(deadlineOf(policy)))
    }
}

/** What is left on [clocks], zero once the end came. */
internal fun CallEnd.left(clocks: Clocks): Duration =
    when (this) {
        CallEnd.Never -> Duration.INFINITE
        is CallEnd.At -> (end.raw - clocks.monotonic.now().raw).nanoseconds.coerceAtLeast(Duration.ZERO)
    }

/** As a wait takes it. */
internal fun CallEnd.on(clocks: Clocks): Until =
    when (this) {
        CallEnd.Never -> Until.Never(clocks)
        is CallEnd.At -> Until.At(clocks, end)
    }
