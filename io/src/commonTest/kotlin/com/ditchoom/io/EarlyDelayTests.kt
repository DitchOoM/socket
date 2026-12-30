@file:OptIn(ExperimentalSansIoApi::class, InternalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [MonotonicClock]'s sleep ([delayUntil]) lasts until the clock has reached the time, also where a `delay` is over early: Node and Android's
 * main thread count whole milliseconds on a clock of their own. Who waits for one time keeps no other timer, so a sleep that ended early was
 * the last.
 */
class EarlyDelayTests {
    /** A clock that has moved by [took] when a delay is over. */
    private class Timer(
        private val took: (millis: Long) -> Long,
    ) : CoroutineDispatcher(),
        Delay,
        Clock {
        val delays = ArrayList<Long>()
        private var nanos = 0L

        override fun now(): Nanos = Nanos(nanos)

        override suspend fun sleepUntil(time: Nanos) = delayUntil(time)

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()

        override fun scheduleResumeAfterDelay(
            timeMillis: Long,
            continuation: CancellableContinuation<Unit>,
        ) {
            delays += timeMillis
            nanos += took(timeMillis) * 1_000_000
            continuation.resume(Unit)
        }
    }

    @Test
    fun aSleepIsNotOverBeforeItsTimeThoughItsDelayIs() {
        // 1 ms early, but for a wait of 1 ms: that one it keeps.
        val timer = Timer { maxOf(it - 1, 1) }
        val ends = ArrayList<Nanos>()
        suspend { timer.sleepUntil(Nanos(10_000_000)) }.startCoroutine(Continuation(timer) { ends += timer.now() })
        assertEquals(listOf(Nanos(10_000_000)), ends)
        assertEquals(listOf(10L, 1L), timer.delays, "the rest is slept as well")
    }

    /** The system's clock under a test's virtual time: that takes no time of the clock's, and a second sleep would take none either. */
    @Test
    fun aDelayOnATestsVirtualTimeIsOverWhenThatSaysSo() {
        val timer = Timer { 0 }
        var over = 0
        suspend { timer.sleepUntil(Nanos(10_000_000)) }.startCoroutine(Continuation(timer) { over++ })
        assertEquals(1, over)
        assertEquals(listOf(10L), timer.delays)
    }

    @Test
    fun aTimeThatHasComeIsNotSleptFor() {
        val timer = Timer { it }
        suspend { timer.sleepUntil(Nanos(0)) }.startCoroutine(Continuation(timer) { it.getOrThrow() })
        assertEquals(emptyList(), timer.delays)
    }
}
