package com.ditchoom.testkit.net

import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue.Does
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** What a dial met at a listener. */
internal enum class Place { Taken, Resets, Refuses }

/** The places for connections a listener of [system] has not accepted yet: the queue it [asked] for, cut to the longest the system gives. */
internal class AcceptQueue(
    system: HostSystem,
    asked: Int,
) {
    private val past = ClientsPastTheAcceptQueue.on(system).does
    private val places = minOf(asked, past.largestQueue)

    private sealed interface State {
        data class Open(
            val waiting: Int,
        ) : State

        data object Closed : State
    }

    private val state = MutableStateFlow<State>(State.Open(0))

    /** Takes a place for one client, or says what the system does to it; where a client waits, this does. */
    suspend fun place(): Place {
        while (true) {
            when (val now = state.value) {
                State.Closed -> return Place.Refuses
                is State.Open ->
                    if (now.waiting < places) {
                        if (state.compareAndSet(now, State.Open(now.waiting + 1))) return Place.Taken
                    } else {
                        when (past) {
                            is Does.Waits -> state.first { it != now }
                            is Does.Resets -> return Place.Resets
                            is Does.Refuses -> return Place.Refuses
                        }
                    }
            }
        }
    }

    /** The server accepted one. */
    fun left() =
        state.update {
            when (it) {
                State.Closed -> it
                is State.Open -> State.Open(it.waiting - 1)
            }
        }

    /** The listener is gone: whoever waits is refused. */
    fun close() {
        state.value = State.Closed
    }
}
