package com.ditchoom.tcp.sansio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** A pump is handed an open link that only it closes, so it starts whatever became of its caller. */
class PumpStartTest {
    @Test
    fun aPumpStartsForACallerCancelledBeforeIt() =
        runBlocking {
            val started = AtomicInteger()
            val caller =
                launch(Dispatchers.Default) {
                    coroutineContext.cancel()
                    onOnePumpThread { started.incrementAndGet() }.let { }
                }
            caller.join()
            assertEquals(1, started.get())
        }

    /** The pump has no job of its own: a cancel of its caller is the pump's, at the wait it is in, and the caller leaves only once the pump did. */
    @Test
    fun aCancelOfTheCallerEndsThePumpFirst() =
        runBlocking {
            val waiting = CompletableDeferred<Unit>()
            val order = ConcurrentLinkedQueue<String>()
            val caller =
                launch(Dispatchers.Default) {
                    try {
                        onOnePumpThread {
                            try {
                                waiting.complete(Unit)
                                awaitCancellation()
                            } finally {
                                order += "pump"
                            }
                        }
                    } finally {
                        order += "caller"
                    }
                }
            waiting.await()
            caller.cancelAndJoin()
            assertEquals(listOf("pump", "caller"), order.toList())
        }

    /** What the pump throws is thrown to its caller, whose other children go on: nothing but the caller hears of it. */
    @Test
    fun whatThePumpThrowsIsTheCallers() =
        runBlocking {
            class Bug : IllegalStateException("a bug in the pump")
            val told =
                withContext(Dispatchers.Default) {
                    try {
                        onOnePumpThread<String> { throw Bug() }
                    } catch (bug: Bug) {
                        yield()
                        "told"
                    }
                }
            assertEquals("told", told)
        }

    /** The pump's answer comes back on the dispatcher the caller runs on, not on the pump's view of it. */
    @Test
    fun theAnswerComesBackToTheCallersOwnDispatcher() =
        runBlocking {
            withContext(Dispatchers.Default) {
                val inside = onOnePumpThread { currentCoroutineContext()[ContinuationInterceptor] }
                assertNotSame(Dispatchers.Default, inside)
                assertSame(Dispatchers.Default, currentCoroutineContext()[ContinuationInterceptor])
            }
        }
}
