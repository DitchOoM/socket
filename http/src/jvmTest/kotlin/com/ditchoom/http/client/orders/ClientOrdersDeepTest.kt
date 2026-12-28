@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.client.orders

import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test

/** The worlds of [ClientOrdersTest] with more orders than a test run has time for: `:http:ordersDeepTest`. */
class ClientOrdersDeepTest {
    private fun every(world: World.() -> Unit) = everyOrder(Effort.Default.withRuns(20_000).withSamples(5_000), world).let { }

    @Test
    fun http1() = every(ClientWorlds.http1)

    @Test
    fun http2() = every(ClientWorlds.http2)

    @Test
    fun silence() = every(ClientWorlds.silence)
}
