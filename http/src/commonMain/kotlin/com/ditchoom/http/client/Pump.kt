package com.ditchoom.http.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job

/**
 * The coroutine that runs a connection's session, for whoever ends the connection. An end may come before the coroutine has begun: it is
 * cancelled as soon as it has then, and a wait for its end waits for its begin too.
 */
internal class Pump {
    private val begun = CompletableDeferred<Job>()

    /** [job] runs the session. Every pump is told this once, or [neverBegins]. */
    fun began(job: Job) = begun.complete(job).let { }

    /** Nothing will run: over. */
    fun neverBegins() = began(Job().also { it.complete() })

    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancel() = begun.invokeOnCompletion { begun.getCompleted().cancel() }.let { }

    suspend fun join() = begun.await().join()
}
