@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** How often the ring's loop enters the kernel, counted at the ring's own calls ([ScriptedKernel]) with operations that do nothing: no socket. */
class RingCallsScriptedTests {
    /** The most entries one call took, of [operations] that were queued while the loop stood in its wait. */
    private fun mostInOneCall(operations: Int): Int {
        val most = AtomicInt(0)
        onAFreshRing {
            val kernel = ScriptedKernel()
            withKernel(kernel) { engine ->
                val inItsWait = CompletableDeferred<Unit>()
                val queued = CompletableDeferred<Unit>()
                kernel.onWait.value = {
                    inItsWait.complete(Unit)
                    runBlocking { queued.await() }
                }
                kernel.afterSubmit.value = { if (it > most.value) most.value = it }
                val first = async(start = CoroutineStart.UNDISPATCHED) { nop(engine) }
                val rest =
                    try {
                        withTimeout(10.seconds) { inItsWait.await() }
                        List(operations) { async(start = CoroutineStart.UNDISPATCHED) { nop(engine) } }
                    } finally {
                        queued.complete(Unit)
                    }
                withTimeout(10.seconds) { (rest + first).awaitAll() }
            }
        }
        return most.value
    }

    /** What a ring saves over readiness: the operations of 32 sockets are one call, where a loop over epoll makes one for each. */
    @Test
    fun thirtyTwoOperationsOfOneTurnAreOneCall() {
        val inOne = mostInOneCall(OPERATIONS)
        assertTrue(inOne >= OPERATIONS, "at most $inOne entries went in one call")
    }

    private companion object {
        const val OPERATIONS = 32
    }
}
