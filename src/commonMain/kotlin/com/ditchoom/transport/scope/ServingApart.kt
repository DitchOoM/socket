package com.ditchoom.transport

import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.startOwed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Runs a server's accept [loop] in this scope, not in the caller's coroutine, and waits for it. A caller that is cancelled leaves at once: the
 * connections are not cut under the client, but told to go away by [stop], in the background, and their owner's end bounds them.
 */
@InternalSocketApi
@OptIn(InternalIoApi::class)
suspend fun CoroutineScope.servingApart(
    stop: suspend () -> Unit,
    loop: suspend () -> Unit,
) {
    val running = async { loop() }
    try {
        running.await()
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) startOwed(begins = Begins.Always, work = { stop() }) { }.let { }
        throw e
    }
}

/** [block]'s value; [stop] runs when it ends, however it ends, also for a caller that was cancelled. */
@InternalSocketApi
suspend inline fun <R> stoppingAfter(
    crossinline stop: suspend () -> Unit,
    block: () -> R,
): R =
    try {
        block()
    } finally {
        withContext(NonCancellable) { stop() }
    }
