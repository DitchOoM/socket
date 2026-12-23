package com.ditchoom.io.testkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The end of a test: runs [teardown] and returns only once it has finished, however the test ended (a cancelled test still closes
 * what it opened) and on real time (a virtual clock would run the limit out while a platform's own close is still on its way). A
 * teardown that does not finish within the limit fails the test and names it, never hangs the run.
 */
suspend fun awaitTeardown(teardown: suspend () -> Unit) {
    withContext(NonCancellable) {
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(TEARDOWN_LIMIT) { teardown() }
                ?: fail("the test's teardown did not finish within $TEARDOWN_LIMIT: something it opened is still open")
        }
    }
}

private val TEARDOWN_LIMIT = 30.seconds
