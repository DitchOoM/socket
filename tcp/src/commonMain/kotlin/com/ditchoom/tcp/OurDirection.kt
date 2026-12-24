@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.Job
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

        /** The FIN (and close_notify before it) was asked for: not yet sent, so not yet ended. [over] once this call is, however it went. */
        class Ending : State {
            val over = Job()
        }

        /** The goodbye began and did not all go: the link was ended, and there is no clean end. */
        data object Cut : State

        data object Ended : State
    }

    private val state = AtomicReference<State>(State.Open)

    /** Ends our direction: true for the call that ended it, false when it was ended already. */
    fun end(): Boolean = state.compareAndSet(State.Open, State.Ended)

    /**
     * Ends our direction with [send] (close_notify, then the FIN), which may wait and may be cancelled: the direction is Ended only once
     * [send] returned. [send] says when its goodbye begins, once it has waited out the writes before it. If it throws, or is cancelled,
     * after that, part of the goodbye may be out and none can be sent again, so [abort] ends the link and the failure goes on; a later call
     * then answers a closed connection, never success. Before that nothing changed, and a later call starts over. A call that finds another
     * one under way waits for it and answers as it went; one after it succeeded sends nothing.
     */
    suspend fun endWith(
        abort: () -> Unit,
        send: suspend (begins: () -> Unit) -> Unit,
    ) {
        while (true) {
            when (val now = state.load()) {
                State.Ended -> return
                State.Cut -> throw TransportException(ClosedFault.Closed)
                is State.Ending -> now.over.join()
                State.Open -> {
                    val ending = State.Ending()
                    if (state.compareAndSet(now, ending)) return endedBy(ending, abort, send)
                }
            }
        }
    }

    private suspend fun endedBy(
        ending: State.Ending,
        abort: () -> Unit,
        send: suspend (begins: () -> Unit) -> Unit,
    ) {
        var begun = false
        var after: State = State.Open
        try {
            send { begun = true }
            after = State.Ended
        } catch (e: Throwable) {
            if (begun) {
                after = State.Cut
                abort()
            }
            throw e
        } finally {
            state.store(after)
            ending.over.complete()
        }
    }

    /** Whether our direction ended: [end] ran, or [endWith] sent the FIN. */
    fun isEnded(): Boolean = state.load() === State.Ended

    /** A write is refused, as it is after our FIN, without touching the socket. */
    fun refuseWrite() {
        if (isEnded()) throw TransportException(ClosedFault.WriteFinished)
    }
}
