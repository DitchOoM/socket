package com.ditchoom.quic.quiche.trace

import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [SharedSync]: closes that end together block one thread, once for all of them. */
class SharedSyncTests {
    @Test
    fun whoeverAsksWhileOneRunsSharesTheNext(): Unit =
        recordedBlocking {
            val entered = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            val runs = AtomicInteger()
            val shared =
                SharedSync {
                    if (runs.incrementAndGet() == 1) {
                        entered.countDown()
                        goOn.await()
                    }
                }
            val first = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { shared.sync() }
            entered.await()
            val rest = List(20) { async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { shared.sync() } }
            assertTrue(rest.none { it.isCompleted }, "what they logged came after the one that runs began")
            goOn.countDown()
            withTimeout(60.seconds) { (rest + first).awaitAll() }
            assertEquals(2, runs.get())
        }
}
