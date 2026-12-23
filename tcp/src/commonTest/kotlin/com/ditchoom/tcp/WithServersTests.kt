package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WithServersTests {
    /** The order that left a socket counted open: the handler's `finally` gets its turn only after the test's body has ended. */
    @Test
    fun whatAHandlerClosesInItsFinallyIsClosedWhenTheBlockHasEnded() =
        runTest {
            var closed = false
            withServers { servers ->
                val serving = CompletableDeferred<Unit>()
                servers.launch {
                    try {
                        serving.complete(Unit)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            repeat(100) { yield() }
                            closed = true
                        }
                    }
                }
                serving.await()
            }
            assertTrue(closed, "the block ended before the handler's finally did")
        }

    @Test
    fun aBodyThatFailsEndsItsServersTooAndKeepsItsFailure() =
        runTest {
            var closed = false
            val failure =
                assertFailsWith<IllegalStateException> {
                    withServers { servers ->
                        val serving = CompletableDeferred<Unit>()
                        servers.launch {
                            try {
                                serving.complete(Unit)
                                awaitCancellation()
                            } finally {
                                closed = true
                            }
                        }
                        serving.await()
                        error("the test's own")
                    }
                }
            assertTrue(closed && failure.message == "the test's own", "closed=$closed, $failure")
        }
}
