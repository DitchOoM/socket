package com.ditchoom.io.message

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The end of a channel's sending direction, however it comes: our finish, our reset, the peer's reset, or the channel's loss. The engine
 * says it ([tell]) once the direction refuses writes; what keeps memory for that direction gives it back then ([whenOver]). On any thread.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
class SendsOver {
    private sealed interface State {
        data object Open : State

        class Waiting(
            val run: () -> Unit,
            val before: State,
        ) : State

        data object Over : State
    }

    private val state = AtomicReference<State>(State.Open)

    /** Runs [run] once, when the direction is over: at once when it is over already. [run] must not suspend, block or throw. */
    fun whenOver(run: () -> Unit) {
        while (true) {
            val now = state.load()
            if (now is State.Over) return run()
            if (state.compareAndSet(now, State.Waiting(run, now))) return
        }
    }

    /** The direction is over. Safe to call again. */
    fun tell() {
        var waiting = state.exchange(State.Over)
        while (waiting is State.Waiting) {
            waiting.run()
            waiting = waiting.before
        }
    }
}
