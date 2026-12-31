@file:OptIn(ProtocolAuthor::class)

package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import kotlin.jvm.JvmInline

/**
 * Why `open` and `openUni` opened no stream: what they answer beside the stream, `Outcome<S, StreamNotOpened>`. A failed open spends no stream
 * id and leaves the connection as it was; only [ConnectionEnded] says that no other open can succeed. No case is ever added behind your `when`.
 */
@ExperimentalIoApi
sealed interface StreamNotOpened : Failure {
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
