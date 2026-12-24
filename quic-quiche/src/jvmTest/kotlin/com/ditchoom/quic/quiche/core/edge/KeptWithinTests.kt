@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What a bounded open returns is never dropped: the caller's cancellation as the open returns releases it. A ready
 * Network.framework connection is opened this way.
 */
class KeptWithinTests {
    @Test
    fun whatIsOpenedAsItsCallerIsCancelledIsReleased() =
        recordedBlocking {
            val released = Collections.synchronizedList(ArrayList<String>())
            launch {
                keptWithin(Until.after(10.seconds, HandClock().clocks()), { released += it }) {
                    // The caller is cancelled after the open finished and before what it opened reached the caller.
                    currentCoroutineContext().job.cancel()
                    OPENED
                }
            }.join()
            assertEquals(listOf(OPENED), released.toList())
        }

    private companion object {
        const val OPENED = "opened"
    }
}
