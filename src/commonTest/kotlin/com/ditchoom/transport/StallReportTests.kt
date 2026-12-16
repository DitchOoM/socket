@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals

class StallReportTests {
    private class Seen {
        val events = mutableListOf<Observed>()
        val lane = Watch.of(Observer { events += it }, DrainStart { it.drain() }) as Watch.On
        val recorder = ConnectRecorder(lane, LinkNames.next("tcp"), 7000, tlsFollows = false)
    }

    @Test
    fun aWaitPastTheThreshold_isToldOnce_andRunsItsBlockExactlyOnce() =
        runTest {
            val seen = Seen()
            var starts = 0
            val result =
                withContext(seen.recorder) {
                    reportingStall(WaitKind.LosingAttemptClose) {
                        starts++
                        delay(STALL_REPORT_AFTER * 3)
                        7
                    }
                }
            assertEquals(7, result)
            assertEquals(1, starts, "the block is an action such as close(); a report must not cancel and restart it")
            assertEquals(listOf<Observed>(StillWaiting(WaitKind.LosingAttemptClose, STALL_REPORT_AFTER, seen.recorder.at)), seen.events)
        }

    @Test
    fun aWaitInsideTheThreshold_tellsNothing() =
        runTest {
            val seen = Seen()
            val result =
                withContext(seen.recorder) {
                    reportingStall(WaitKind.Close) {
                        delay(STALL_REPORT_AFTER / 2)
                        7
                    }
                }
            assertEquals(7, result)
            assertEquals(emptyList(), seen.events)
        }
}
