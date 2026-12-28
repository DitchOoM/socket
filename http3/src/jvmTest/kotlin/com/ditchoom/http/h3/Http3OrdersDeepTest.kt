@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.sansio.testkit.orders.Effort
import kotlin.test.Test

/** [Http3OrdersTest] with more orders than a test run has time for: `:http3:ordersDeepTest`. */
class Http3OrdersDeepTest {
    @Test
    fun everyCallHearsOneEndWhateverComesFirst() = Http3OrdersTest().every(Effort.Default.withRuns(4_000).withSamples(500)).let { }
}
