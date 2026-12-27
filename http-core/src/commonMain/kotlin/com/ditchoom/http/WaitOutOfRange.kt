package com.ditchoom.http

import com.ditchoom.io.Deadline
import kotlin.time.Duration

/**
 * A setting of an HTTP/1.1, HTTP/2 or HTTP/3 connection was given [wait], a wait its setting cannot take: not above zero (a server's
 * head, content, write and idle waits, HTTP/2's settings, ping, close and abuse waits) or below zero (a client's 100-continue wait).
 * One refusal, by one name, for the whole family.
 */
@ExperimentalHttpApi
public class WaitOutOfRange(
    public val wait: Duration,
) : IllegalArgumentException() {
    override fun toString(): String = "WaitOutOfRange($wait)"
}

/**
 * [wait] if it is a wait a server setting can take: [Deadline.UntilClosed], or [Deadline.Within] a duration above zero. A [Deadline.Within]
 * of an infinite duration is [Deadline.UntilClosed].
 *
 * @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero.
 */
@InternalHttpApi
public fun positiveWait(wait: Deadline): Deadline =
    when (wait) {
        Deadline.UntilClosed -> wait
        is Deadline.Within -> {
            if (!wait.duration.isPositive()) throw WaitOutOfRange(wait.duration)
            if (wait.duration.isInfinite()) Deadline.UntilClosed else wait
        }
    }
