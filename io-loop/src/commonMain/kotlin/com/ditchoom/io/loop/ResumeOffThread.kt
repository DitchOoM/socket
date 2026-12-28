package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ownWork
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Resumes this continuation with [result] without running its caller's code on the calling thread: a transport
 * thread (a selector loop, the JDK's completion-handler thread) must not run user code.
 *
 * Whether a resume would run here is the dispatcher's own answer, [CoroutineDispatcher.isDispatchNeeded]:
 * `Dispatchers.Unconfined`, an `UnconfinedTestDispatcher`, an `immediate` dispatcher on its own thread and any
 * dispatcher that says no all resume inline, and so does an interceptor that is not a [CoroutineDispatcher] (it
 * is unknown). Those continuations are handed to [ownWork]; every other one is resumed directly and
 * costs the one hand-off its own dispatcher costs. A dispatcher that throws, asked either question, loses only its
 * own caller's continuation: the throw stops here.
 */
@InternalIoApi
fun <T> CancellableContinuation<T>.resumeOffThisThread(result: Result<T>) {
    if (!isActive) return
    when (val interceptor = context[ContinuationInterceptor]) {
        is CoroutineDispatcher ->
            try {
                if (interceptor.isDispatchNeeded(context)) resumeWith(result) else resumeOnOwnWork(result)
            } catch (_: Throwable) {
                // Already resumed, or no resume can be made: the dispatcher refuses, and there is no other for its caller.
            }
        else -> resumeOnOwnWork(result)
    }
}

private fun <T> CancellableContinuation<T>.resumeOnOwnWork(result: Result<T>) {
    ownWork.dispatch(EmptyCoroutineContext) { resumeWith(result) }
}
