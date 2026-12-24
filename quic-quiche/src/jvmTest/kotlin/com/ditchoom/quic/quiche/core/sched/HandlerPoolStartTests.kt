package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/** A pool's threads start whatever the application does with the dispatchers it shares with the library. */
class HandlerPoolStartTests {
    /** The application blocks every thread `Dispatchers.IO` gives it, and keeps them until the pool ran a handler's step. */
    @Test
    fun handlersRunWhileTheApplicationBlocksAllOfDispatchersIo() =
        recordedBlocking {
            val release = CountDownLatch(1)
            val pool = HandlerPool(HandlerThreads.Own(HandlerPool.CLIENT_THREADS), "io-full", ::testContained, clock = StillClock)
            try {
                // Dispatchers.IO starts its tasks in order: what is given to it after these waits behind them.
                repeat(IO_TASKS) { launch(Dispatchers.IO) { release.await() } }
                pool.enter()
                val ran = CompletableDeferred<Unit>()
                pool.lane(HandlerOutbox(), LaneName("c")).dispatch(EmptyCoroutineContext, Runnable { ran.complete(Unit) })
                withTimeout(HANG) { ran.await() }
            } finally {
                release.countDown()
                pool.leave()
                pool.stop()
            }
        }

    private companion object {
        /** More tasks than `Dispatchers.IO` runs at once. */
        val IO_TASKS = 2 * maxOf(64, Runtime.getRuntime().availableProcessors())

        /** The hang guard: nothing here takes time. */
        val HANG = 10.seconds
    }
}
