package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * [runBlocking] for a test body whose connections' flight recordings are written when it fails; the failure is a
 * [RecordedFailure] that names the files.
 */
fun <T> recordedBlocking(
    context: CoroutineContext = EmptyCoroutineContext,
    body: suspend CoroutineScope.() -> T,
): T {
    installCoroutineProbes()
    val site = Throwable()
    val trail = startResumeTrail(trailEventsOf(context))
    val watch = WatchHold()
    try {
        return runBlocking(context + trail.element) { TestFlights.around(site, coroutineContext.job, trail, watch) { body() } }
    } finally {
        watch.end()
    }
}
