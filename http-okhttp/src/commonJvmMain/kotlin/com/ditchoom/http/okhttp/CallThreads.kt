package com.ditchoom.http.okhttp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Where calls run and where an app's request bodies are written. Every call has a thread of the app's blocked in `execute`, so what it waits
 * for must never wait for a thread: not one of `Dispatchers.Default` or `Dispatchers.IO`, which those callers may hold all of, and not one of
 * a bounded set of our own, which bodies that make calls themselves could hold all of. This view of the scheduler has no bound: work that is
 * ready has a thread, an idle one or a new one. That is one for each request body being written, at most, and few for all the calls
 * together, which never block theirs.
 */
internal val callThreads: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)

/**
 * Asked at the start of each call that blocks its caller (`execute`; `enqueue` runs on the dispatcher, so it never meets a main thread):
 * the platform's main thread may not wait for the network, and is told so with the exception it knows, as it is by OkHttp.
 */
internal fun interface MainThreadGuard {
    fun check()
}
