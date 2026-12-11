package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * What [DeadlineQueue.nextDue] answers: the time the queue next needs looking at, or [None] when there is nothing to
 * wait for. A primitive, so a pass allocates nothing; no deadline is ever due at [Long.MAX_VALUE].
 */
@kotlin.jvm.JvmInline
@InternalIoApi
value class NextDue private constructor(
    private val nanos: Long,
) {
    /** Calls [due] with the time the earliest deadline worth waking for falls due, a far disarmed one included; [none] when nothing is worth waiting for. */
    inline fun <R> fold(
        none: () -> R,
        due: (nanos: Long) -> R,
    ): R = if (this == None) none() else due(dueNanos())

    @PublishedApi
    internal fun dueNanos(): Long = nanos

    companion object {
        /** Nothing worth waiting for: nothing armed, or only disarmed deadlines too near to sleep towards. */
        val None = NextDue(Long.MAX_VALUE)

        fun at(nanos: Long): NextDue = NextDue(nanos)
    }
}
