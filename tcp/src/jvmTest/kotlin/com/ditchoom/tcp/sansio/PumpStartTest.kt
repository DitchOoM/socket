package com.ditchoom.tcp.sansio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
