package com.ditchoom.quic.quiche.core.edge

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** How a served connection's block ended; each end closes the connection its own way. */
internal sealed interface ConnectionBlockEnd {
    data object Returned : ConnectionBlockEnd

    /** Its scope was cancelled: the work will never finish, but the handler did not fail. */
    data object Cancelled : ConnectionBlockEnd

    data object Threw : ConnectionBlockEnd
}

/** What the block's end was: a throw out of a coroutine that was cancelled in the meantime is the cancellation's, not a failure. */
internal suspend fun ConnectionBlockEnd.settled(): ConnectionBlockEnd =
    when (this) {
        ConnectionBlockEnd.Returned -> this
        ConnectionBlockEnd.Cancelled, ConnectionBlockEnd.Threw ->
            if (currentCoroutineContext().isActive) ConnectionBlockEnd.Threw else ConnectionBlockEnd.Cancelled
    }
