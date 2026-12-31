@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.io.Deadline
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * When a call's wait is over: a point of a clock, not a length of time. A call makes one as it begins and gives it to every read it needs, so
 * no part of an answer that arrives meanwhile begins the wait again, as handing the duration on would. It means something only on the clock
 * it was made with, a stream's [QuicReadSeam.clock].
 */
@InternalQuicApi
@JvmInline
value class WaitEnd private constructor(
    private val raw: Long,
) {
    /** What is left of the wait on [clock], in whole nanoseconds: [Duration.ZERO] once it is over, [Duration.INFINITE] of [Never]. */
    fun left(clock: Clock): Duration {
        if (raw == NEVER) return Duration.INFINITE
        val left = raw - clock.now().raw
        return if (left > 0) left.nanoseconds else Duration.ZERO
    }

    /** [left] as a wait of its own: what a call that waits in parts gives to its next part. */
    fun deadline(clock: Clock): Deadline = if (raw == NEVER) Deadline.UntilClosed else Deadline.Within(left(clock))

    override fun toString(): String = if (raw == NEVER) "WaitEnd.Never" else "WaitEnd($raw)"

    companion object {
        private const val NEVER = Long.MAX_VALUE

        /** The wait is never over. */
        val Never: WaitEnd = WaitEnd(NEVER)

        /** A wait of [wait] that begins now on [clock], which is not read for one without an end. */
        fun of(
            wait: Duration,
            clock: Clock,
        ): WaitEnd {
            if (wait.isInfinite()) return Never
            val now = clock.now().raw
            val length = wait.inWholeNanoseconds
            return if (length > NEVER - maxOf(now, 0L)) Never else WaitEnd(now + length)
        }
    }
}
