package com.ditchoom.socket.tcp.sansio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor

/**
 * Runs [pump] with the pump's three coroutines (the lane, the reader, the writer) taking turns on one thread of the
 * caller's dispatcher, when that dispatcher is a shared pool ([spreadsOverThreads]). They hand work to each other several
 * times a read; on a pool each hand-off woke another worker, and on a view that runs one task at a time it queues behind
 * the running one instead (an Android TLS download: 352 context switches a MiB against 20, 28% less CPU). Any other
 * dispatcher (a thread of the caller's own, a view, a test's) is left as it is.
 */
internal suspend fun <T> onOnePumpThread(pump: suspend () -> T): T {
    val dispatcher = currentCoroutineContext()[ContinuationInterceptor]
    if (dispatcher !is CoroutineDispatcher || !spreadsOverThreads(dispatcher)) return pump()
    return withContext(dispatcher.limitedParallelism(1)) { pump() }
}

/** Whether [dispatcher] is one of this platform's shared pools of threads; never where there is one thread. */
internal expect fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean
