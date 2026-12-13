package com.ditchoom.testshared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * The contract of a module's `internal suspend inline fun buildOffTheCallersThread(onAbandoned, block)`, written once.
 *
 * `network-monitor` and `quic` each own a copy of that function (neither may depend on the other), so each module's
 * commonTest compiles this one file through `kotlin.srcDir("../test-shared/blocking-work/kotlin")` and passes its own
 * function in as [build]. The function owns what it built until the caller receives it: a caller cancelled while the
 * build is still running never gets the result, so the result must be handed to `onAbandoned` (which closes it)
 * instead of leaking.
 *
 * The cancel arrives from inside the build (the build cancels its own caller, then returns), so the test needs no latch,
 * no blocking wait and no second thread of its own: it runs unchanged on every target, JS and wasm included.
 */
internal suspend fun assertACallerCancelledDuringTheBuildAbandonsTheResult(
    build: suspend (onAbandoned: (String) -> Unit, block: () -> String) -> String,
) {
    val abandoned = CompletableDeferred<String>()
    val call =
        CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
            val caller = currentCoroutineContext().job
            build({ abandoned.complete(it) }) {
                caller.cancel()
                "built"
            }
        }
    assertFailsWith<CancellationException> { call.await() }
    assertEquals("built", abandoned.await())
}

/** The other half: a caller that receives the result owns it, so nothing is abandoned. */
internal suspend fun assertAResultTheCallerReceivesIsNotAbandoned(
    build: suspend (onAbandoned: (String) -> Unit, block: () -> String) -> String,
) {
    val abandoned = CompletableDeferred<String>()
    assertEquals("built", build({ abandoned.complete(it) }) { "built" })
    assertFalse(abandoned.isCompleted, "a result the caller received was also handed to onAbandoned")
}
