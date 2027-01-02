@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.awaitOrUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds

/** An application blocks every thread of the default dispatcher, each in a close of its own for example. The limit still ends the wait. */
class CloseWithoutAWorkerTests {
    @Test
    fun theLimitNeedsNoThreadOfTheDefaultDispatcher() {
        val workers = maxOf(2, Runtime.getRuntime().availableProcessors())
        val busy = CountDownLatch(workers)
        val over = CountDownLatch(1)
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        repeat(workers) {
            scope.launch {
                busy.countDown()
                over.await()
            }
        }
        try {
            busy.await()
            val clock = Clocks.System.monotonic
            // Where it needs one of them it never returns, and the watchdog of the test task says where it hangs.
            runBlocking { clock.awaitOrUntil(clock.now().after(1.milliseconds)) { awaitCancellation() } }
        } finally {
            over.countDown()
        }
    }
}
