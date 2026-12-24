package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Who a rig's virtual time stops for: its own thread, whose waits are part of its order, and no other. */
class PairTimerTests {
    @Test
    fun aWaitOfTheRigsThreadIsAStopOfItsTime() =
        recordedBlocking {
            var now = Nanos(0L)
            val timer = PairTimer { now }
            val waits = launch(start = CoroutineStart.UNDISPATCHED) { timer.until(Nanos(50L)) }
            assertEquals(50L, timer.due())
            now = Nanos(50L)
            timer.wake(now)
            waits.join()
            assertEquals(1L, timer.wakes)
            assertEquals(Long.MAX_VALUE, timer.due())
        }

    @Test
    fun aWaitOfAnotherThreadIsWokenByTheTimeAndNeverMovesIt() =
        recordedBlocking {
            val timer = PairTimer { Nanos(0L) }
            val inPlace = CompletableDeferred<Unit>()
            val waits =
                launch(Dispatchers.Default) {
                    launch(start = CoroutineStart.UNDISPATCHED) { timer.until(Nanos(50L)) }
                    inPlace.complete(Unit)
                }
            withTimeout(HANG) { inPlace.await() }
            assertEquals(Long.MAX_VALUE, timer.due(), "another thread's wait is no stop of the rig's time")
            timer.wake(Nanos(50L))
            withTimeout(HANG) { waits.join() }
            assertEquals(0L, timer.wakes)
        }

    private companion object {
        val HANG = 30.seconds
    }
}
