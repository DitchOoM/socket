package com.ditchoom.quic

import com.ditchoom.testshared.assertACallerCancelledDuringTheBuildAbandonsTheResult
import com.ditchoom.testshared.assertAResultTheCallerReceivesIsNotAbandoned
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The shared contract (`test-shared/blocking-work`) against this module's [buildOffTheCallersThread]. */
class BuildOffTheCallersThreadTest {
    @Test
    fun aResultBuiltAfterTheCallerWasCancelledIsAbandonedNotLeaked() =
        recordedTest(timeout = 1.minutes) {
            assertACallerCancelledDuringTheBuildAbandonsTheResult { onAbandoned, block ->
                buildOffTheCallersThread(onAbandoned = onAbandoned, block = block)
            }
        }

    @Test
    fun aResultTheCallerReceivesIsNotAbandoned() =
        recordedTest(timeout = 1.minutes) {
            assertAResultTheCallerReceivesIsNotAbandoned { onAbandoned, block ->
                buildOffTheCallersThread(onAbandoned = onAbandoned, block = block)
            }
        }
}
