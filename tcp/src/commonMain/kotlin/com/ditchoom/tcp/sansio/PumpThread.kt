package com.ditchoom.tcp.sansio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.ContinuationInterceptor

/**
 * Runs [pump] with the pump's three coroutines (the lane, the reader, the writer) taking turns on one thread of the
 * caller's dispatcher, when that dispatcher is a shared pool ([spreadsOverThreads]). They hand work to each other several
 * times a read; on a pool each hand-off woke another worker, and on a view that runs one task at a time it queues behind
 * the running one instead (an Android TLS download: 352 context switches a MiB against 20, 28% less CPU). Any other
 * dispatcher (a thread of the caller's own, a view, a test's) is left as it is. The view is of a pool that is not closed while a pump runs
 * on it: the view of a closed executor runs the pump on `Dispatchers.IO` instead of refusing it (see `startOwed`).
 *
 * [pump] always starts, also when the caller was cancelled before it could: it is handed an open link, which only it
 * closes, and it learns of the cancellation at its first wait. (`withContext` never ran its block for a caller cancelled
 * by then, and the link stayed open with nobody holding it.)
 */
internal suspend fun <T> onOnePumpThread(pump: suspend () -> T): T {
    val dispatcher = currentCoroutineContext()[ContinuationInterceptor]
    if (dispatcher !is CoroutineDispatcher || !spreadsOverThreads(dispatcher)) return pump()
    // Not startOwed: what the pump answers is this function's answer, and a shared pool refuses no work.
    @Suppress("ATOMIC_START")
    return coroutineScope { async(dispatcher.limitedParallelism(1), CoroutineStart.ATOMIC) { pump() }.await() }
}

/** Whether [dispatcher] is one of this platform's shared pools of threads; never where there is one thread. */
internal expect fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean
