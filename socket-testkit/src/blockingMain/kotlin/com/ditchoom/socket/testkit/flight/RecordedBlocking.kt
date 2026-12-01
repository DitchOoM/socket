package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CoroutineScope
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
    val site = Throwable()
    return TestFlights.around(site) { runBlocking(context, body) }
}
