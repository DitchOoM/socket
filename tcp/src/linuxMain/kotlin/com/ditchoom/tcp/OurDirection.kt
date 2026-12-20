@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import platform.posix.EPIPE
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Whether this side already ended its own direction with `closeWrite` (`shutdown(SHUT_WR)`, after close_notify under TLS). The
 * kernel does not say so, and a send after it answers `EPIPE`, which is the peer's reset to every other reader of that errno: this
 * is how a write after our own FIN is told from one after the peer's reset, and why `closeWrite` twice sends nothing the second time.
 */
internal class OurDirection {
    private sealed interface State {
        data object Open : State

        data object Ended : State
    }

    private val state = AtomicReference<State>(State.Open)

    /** Ends our direction: true for the call that ended it, false when it was ended already. */
    fun end(): Boolean = state.compareAndSet(State.Open, State.Ended)

    /** A write is refused, as it is after our FIN, without touching the socket. */
    fun refuseWrite() {
        if (state.load() === State.Ended) throw TransportException(ClosedFault.WriteFinished)
    }

    /** What a send's `-errno` means: after our own FIN an `EPIPE` is [ClosedFault.WriteFinished], any other is [mapErrnoToException]'s. */
    fun sendFailure(
        errorCode: Int,
        operation: String,
    ): TransportException =
        if (errorCode == EPIPE && state.load() === State.Ended) {
            TransportException(ClosedFault.WriteFinished)
        } else {
            mapErrnoToException(errorCode, operation)
        }
}

/** Whether a send that failed with [failure] ends the link: a closed one does, but not a write after our own FIN (reads go on). */
internal fun endsTheLink(failure: TransportException): Boolean = failure.failure is TransportFailure.Closed && failure.failure !== ClosedFault.WriteFinished
