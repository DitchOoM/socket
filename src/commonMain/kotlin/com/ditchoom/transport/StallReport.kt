package com.ditchoom.transport

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] once. When the connect it is part of is observed and [block] still runs after [STALL_REPORT_AFTER], the
 * observer is told [StillWaiting] for [what]. With no observer nothing is started, told or printed (a slow step with no
 * observer is silent). [block] is never interrupted or restarted.
 */
@InternalSocketApi
suspend fun <T> reportingStall(
    what: WaitKind,
    block: suspend () -> T,
): T {
    val recorder = currentCoroutineContext()[ConnectRecorder] ?: return block()
    return coroutineScope {
        val watchdog =
            launch {
                delay(STALL_REPORT_AFTER)
                recorder.stillWaiting(what, STALL_REPORT_AFTER)
            }
        try {
            block()
        } finally {
            watchdog.cancel()
        }
    }
}

internal val STALL_REPORT_AFTER = 5.seconds
