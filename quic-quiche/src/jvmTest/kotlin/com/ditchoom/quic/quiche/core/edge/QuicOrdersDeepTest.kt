@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.sansio.testkit.orders.Effort
import kotlin.test.Test

/** [QuicOrdersTests] with more orders than a test run has time for: `:quic-quiche:ordersDeepTest`. */
class QuicOrdersDeepTest {
    @Test
    fun everyRequestIsOverAndTheEndIsTheRightSides() = QuicOrdersTests().every(Effort.Default.withRuns(4_000).withSamples(500)).let { }
}
