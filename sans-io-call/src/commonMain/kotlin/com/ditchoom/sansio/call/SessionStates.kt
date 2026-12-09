package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.SessionStateSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A session's [SessionState] as a [StateFlow], for apps. Give it to the session (`Session(…, states)`) and read or
 * collect [state] anywhere. It is set by the session at the transition itself, on its lane, before anything observes it,
 * so `state.value` is never behind the session (an `Observer` is delivered later, on another thread). Starts
 * [SessionState.Idle]; one `SessionStates` follows one session.
 */
@ExperimentalSansIoApi
public class SessionStates : SessionStateSink {
    private val flow = MutableStateFlow<SessionState>(SessionState.Idle)

    /** The latest state; a slow collector sees the newest, as a `StateFlow` does. */
    public val state: StateFlow<SessionState> = flow.asStateFlow()

    override fun entered(state: SessionState) {
        flow.value = state
    }

    override fun toString(): String = "SessionStates(${flow.value})"
}
