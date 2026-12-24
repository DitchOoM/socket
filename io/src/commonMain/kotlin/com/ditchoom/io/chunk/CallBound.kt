@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** The one bound of a call that waits several times (for its turn, for each piece): every wait has what is left of it. */
@JvmInline
internal value class CallBound private constructor(
    private val until: Nanos,
) {
    /** What is left on [clock], the clock it was made on: not positive once it passed, [Duration.INFINITE] for a call without a bound. */
    fun left(clock: Clock): Duration = if (until.raw == Long.MAX_VALUE) Duration.INFINITE else (until.raw - clock.now().raw).nanoseconds

    companion object {
        /** [bound] from now on; a call without one reads no clock. */
        fun of(
            bound: Duration,
            clock: Clock,
        ): CallBound = CallBound(if (bound.isInfinite()) Nanos(Long.MAX_VALUE) else clock.now().after(bound))
    }
}
