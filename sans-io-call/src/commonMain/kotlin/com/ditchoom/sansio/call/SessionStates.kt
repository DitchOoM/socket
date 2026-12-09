package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A session's [SessionState] as a [StateFlow], for apps: an [Observer] that keeps the last [SessionChanged]. Give it to
 * the session (`Session(…, observer = states)`, composed with others by `+`) and collect [state] anywhere. Starts
 * [SessionState.Idle].
 */
@ExperimentalSansIoApi
public class SessionStates : Observer {
    private val flow = MutableStateFlow<SessionState>(SessionState.Idle)

    /** The latest state; a slow collector sees the newest, as a `StateFlow` does. */
    public val state: StateFlow<SessionState> = flow.asStateFlow()

    override fun seen(event: Observed) {
        if (event is SessionChanged) flow.value = event.state
    }

    override fun toString(): String = "SessionStates(${flow.value})"
}
