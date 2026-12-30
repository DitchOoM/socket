@file:OptIn(ProtocolAuthor::class)

package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import kotlin.jvm.JvmInline

/**
 * What an open of a stream came to: the stream, or why none was opened. No outcome of an open is an exception, and a
 * failed open spends no stream id and leaves the connection as it was.
 */
@ExperimentalIoApi
sealed interface StreamOpen<out S> {
    /** [stream] was opened. */
    @JvmInline
    value class Opened<out S>(
        val stream: S,
    ) : StreamOpen<S>

    /** [opened] of the stream, or [notOpened] of why there is none. */
    fun <T> fold(
        opened: (S) -> T,
        notOpened: (StreamNotOpened) -> T,
    ): T =
        when (this) {
            is Opened -> opened(stream)
            is StreamNotOpened -> notOpened(this)
        }
}

/** Why no stream was opened. The connection is as it was: only [ConnectionEnded] says that no other open can succeed. */
@ExperimentalIoApi
sealed interface StreamNotOpened :
    StreamOpen<Nothing>,
    Failure {
    /** The connection ended, or passed its close point, with [end]. Its [kind] is the end's. */
    @JvmInline
    value class ConnectionEnded(
        val end: End,
    ) : StreamNotOpened {
        override val kind: FailureKind get() = end.kind

        override fun toString(): String = "Failure/Io/StreamNotOpened/ConnectionEnded($end)"
    }

    /** The wait at the peer's stream limit ran out. A later open may succeed. */
    data object DeadlinePassed : StreamNotOpened {
        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = "Failure/Io/StreamNotOpened/DeadlinePassed"
    }

    /** An interceptor answered the open with [failure] of its own and no stream was opened. Its [kind] is the failure's. */
    @JvmInline
    value class Intercepted(
        val failure: Failure,
    ) : StreamNotOpened {
        override val kind: FailureKind get() = failure.kind

        override fun toString(): String = "Failure/Io/StreamNotOpened/Intercepted($failure)"
    }
}
