package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.SessionWatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A session's [SessionState] as a [StateFlow], for apps: give it to the session as its watch, collect [state]
 * anywhere. Starts [SessionState.Idle]. Setting it on the lane never blocks or suspends.
 */
@ExperimentalSansIoApi
public class SessionStates : SessionWatch {
    private val flow = MutableStateFlow<SessionState>(SessionState.Idle)

    /** The latest state; a slow collector sees the newest, as a `StateFlow` does. */
    public val state: StateFlow<SessionState> = flow.asStateFlow()

    override fun changed(state: SessionState) {
        flow.value = state
    }

    override fun toString(): String = "SessionStates(${flow.value})"
}
