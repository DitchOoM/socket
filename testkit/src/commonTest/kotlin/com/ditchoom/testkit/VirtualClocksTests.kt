@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.testkit

import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

class VirtualClocksTests {
    /** Work that has a dispatcher of its own (a timer many sockets share) asks for its wake there: the time it waits for is the test's all the same. */
    @Test
    fun aWakeAskedForOnARealDispatcherComesWhenTheTestsTimeDoes() =
        runTest {
            val clock = testScheduler.virtualClocks().monotonic
            var wakes = 0
            val shot = clock.wakeAt(Nanos(1.hours.inWholeNanoseconds), Dispatchers.Default) { wakes++ }
            runCurrent()
            assertEquals(0, wakes)
            advanceTimeBy(1.hours)
            runCurrent()
            assertEquals(1, wakes)
            shot.cancel()
        }
}
