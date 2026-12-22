@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Whether this side already ended its own direction with `closeWrite` (a FIN, after close_notify under TLS), for the engines whose
 * platform does not say so itself: a send after it must answer [ClosedFault.WriteFinished] (`End.WeFinished`), not hit the socket
 * (Linux answers `EPIPE`, the peer's reset to every other reader of that errno; Network.framework and Node take the bytes or
 * fail them later). It is also why `closeWrite` twice sends nothing the second time.
 */
internal class OurDirection {
    private sealed interface State {
        data object Open : State

        /** The FIN (and close_notify before it) is on its way: not yet sent, so not yet ended. */
        data object Ending : State

        data object Ended : State
    }

    private val state = AtomicReference<State>(State.Open)

    /** Ends our direction: true for the call that ended it, false when it was ended already. */
    fun end(): Boolean = state.compareAndSet(State.Open, State.Ended)

    /**
     * Ends our direction with [send] (close_notify, then the FIN), which may wait and may be cancelled: the direction is Ended only once
     * [send] returned. If it throws, or is cancelled, part of the goodbye may be out and none can be sent again, so [abort] ends the
     * link and the failure goes on; a later call then answers a closed connection, never success. A second call after the first
     * succeeded sends nothing.
     */
    suspend fun endWith(
        abort: () -> Unit,
        send: suspend () -> Unit,
    ) {
        if (!state.compareAndSet(State.Open, State.Ending)) {
            if (state.load() === State.Ending) throw TransportException(ClosedFault.Closed)
            return
        }
        try {
            send()
        } catch (e: Throwable) {
            abort()
            throw e
        }
        state.store(State.Ended)
    }

    /** Whether our direction ended: [end] ran, or [endWith] sent the FIN. */
    fun isEnded(): Boolean = state.load() === State.Ended

    /** A write is refused, as it is after our FIN, without touching the socket. */
    fun refuseWrite() {
        if (isEnded()) throw TransportException(ClosedFault.WriteFinished)
    }
}
