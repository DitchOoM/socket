package com.ditchoom.tcp.sansio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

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
 *
 * The pump runs under the caller's own job, moved to the view and back, with no job of its own between them: it runs for as
 * long as its connection is open, and a scope and a deferred that only wait for it are memory an idle connection
 * keeps. Whatever it starts is a child of the scope it opens itself. Its answer is given also to a caller
 * cancelled meanwhile.
 */
internal suspend fun <T> onOnePumpThread(pump: suspend () -> T): T {
    val dispatcher = currentCoroutineContext()[ContinuationInterceptor]
    if (dispatcher !is CoroutineDispatcher || !spreadsOverThreads(dispatcher)) return pump()
    val view = dispatcher.limitedParallelism(1)
    // Dispatched whatever became of the caller's job: a raw start and a raw resume look at no cancellation.
    return suspendCoroutine { caller -> pump.startCoroutine(BackTo(caller, caller.context + view)) }
}

/** Runs in [context], and answers [caller]: in one object, as both live for as long as the connection. */
private class BackTo<T>(
    private val caller: Continuation<T>,
    override val context: CoroutineContext,
) : Continuation<T> {
    override fun resumeWith(result: Result<T>) = caller.resumeWith(result)
}

/** Whether [dispatcher] is one of this platform's shared pools of threads; never where there is one thread. */
internal expect fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean
