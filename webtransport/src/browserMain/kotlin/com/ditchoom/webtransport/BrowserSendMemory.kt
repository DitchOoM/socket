@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.End
import kotlinx.coroutines.CompletableDeferred

/** The memory [sends] keep for reuse, given back when the stream's sending direction is over ([over]) or its session ended first. */
internal class BrowserSendMemory(
    private val sends: ScopedSends,
    sessionEnd: CompletableDeferred<End>,
) {
    private val withSession = sessionEnd.invokeOnCompletion { sends.close() }

    fun over() {
        // The session outlives the stream: it must not go on holding it.
        withSession.dispose()
        sends.close()
    }
}
