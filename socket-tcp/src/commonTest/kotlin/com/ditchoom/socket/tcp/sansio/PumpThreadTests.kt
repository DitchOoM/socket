package com.ditchoom.socket.tcp.sansio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TimeSource

@OptIn(ExperimentalAtomicApi::class)
class PumpThreadTests {
    /** A pump started on the shared pool: its coroutines never run at once, so a hand-off between them wakes no thread. */
    @Test
    fun aPumpOnTheSharedPoolRunsOneCoroutineAtATime() =
        runTest {
            val inside = AtomicInt(0)
            val most = AtomicInt(0)
            withContext(Dispatchers.Default) {
                onOnePumpThread {
                    coroutineScope {
                        repeat(PUMP_COROUTINES) {
                            launch {
                                repeat(TURNS) {
                                    val now = inside.incrementAndFetch()
                                    if (now > most.load()) most.store(now)
                                    val began = TimeSource.Monotonic.markNow()
                                    while (began.elapsedNow() < TURN) Unit // a turn's work, not a suspension
                                    inside.decrementAndFetch()
                                    kotlinx.coroutines.yield()
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(1, most.load(), "the pump's coroutines ran at once on the shared pool")
        }

    /** A dispatcher of the caller's own (a test's, a pinned thread, a view) is the pump's as it is. */
    @Test
    fun aDispatcherOfTheCallersOwnIsLeftAsItIs() =
        runTest {
            val own = StandardTestDispatcher(testScheduler)
            withContext(own) {
                onOnePumpThread {
                    assertSame<CoroutineDispatcher?>(
                        own,
                        currentCoroutineContext()[ContinuationInterceptor] as? CoroutineDispatcher,
                    )
                }
            }
        }

    private companion object {
        const val PUMP_COROUTINES = 3
        const val TURNS = 200
        val TURN = 50.microseconds
    }
}
