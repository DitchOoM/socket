package com.ditchoom.network

import com.ditchoom.network.internal.buildOffTheCallersThread
import com.ditchoom.testshared.assertACallerCancelledDuringTheBuildAbandonsTheResult
import com.ditchoom.testshared.assertAResultTheCallerReceivesIsNotAbandoned
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The shared contract (`test-shared/blocking-work`) against this module's [buildOffTheCallersThread]. */
class BuildOffTheCallersThreadTest {
    @Test
    fun aResultBuiltAfterTheCallerWasCancelledIsAbandonedNotLeaked() =
        runTest(timeout = 1.minutes) {
            assertACallerCancelledDuringTheBuildAbandonsTheResult { onAbandoned, block ->
                buildOffTheCallersThread(onAbandoned = onAbandoned, block = block)
            }
        }

    @Test
    fun aResultTheCallerReceivesIsNotAbandoned() =
        runTest(timeout = 1.minutes) {
            assertAResultTheCallerReceivesIsNotAbandoned { onAbandoned, block ->
                buildOffTheCallersThread(onAbandoned = onAbandoned, block = block)
            }
        }
}
