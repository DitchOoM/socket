package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure

/**
 * What an open of a stream came to: the stream, or why none was opened. No outcome of an open is an exception, and a
 * failed open spends no stream id and leaves the connection as it was.
 */
@ExperimentalIoApi
sealed interface StreamOpen<out S> {
    /** [stream] was opened. */
    class Opened<out S>(
        val stream: S,
    ) : StreamOpen<S>

    /** Why no stream was opened. */
    sealed interface NotOpened : StreamOpen<Nothing> {
        /** The connection ended, or passed its close point, with [end]. */
        class ConnectionEnded(
            val end: End,
        ) : NotOpened {
            override fun equals(other: Any?): Boolean = other is ConnectionEnded && other.end == end

            override fun hashCode(): Int = end.hashCode()

            override fun toString(): String = "ConnectionEnded($end)"
        }

        /** The wait at the peer's stream limit ran out. A later open may succeed. */
        data object DeadlinePassed : NotOpened

        /** An interceptor answered the open with [failure] of its own and no stream was opened. */
        class Intercepted(
            val failure: Failure,
        ) : NotOpened {
            override fun equals(other: Any?): Boolean = other is Intercepted && other.failure == failure

            override fun hashCode(): Int = failure.hashCode()

            override fun toString(): String = "Intercepted($failure)"
        }
    }

    /** [opened] of the stream, or [notOpened] of why there is none. */
    fun <T> fold(
        opened: (S) -> T,
        notOpened: (NotOpened) -> T,
    ): T =
        when (this) {
            is Opened -> opened(stream)
            is NotOpened -> notOpened(this)
        }
}
