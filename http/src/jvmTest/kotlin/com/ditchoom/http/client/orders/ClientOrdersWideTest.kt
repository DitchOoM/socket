@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.client.orders

import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test

/** The worlds of [ClientOrdersTest] in 4,000 orders each, in every run of the JVM's tests, where an order costs a fraction of a millisecond. */
class ClientOrdersWideTest {
    private fun every(world: World.() -> Unit) = everyOrder(Effort.Default.withRuns(4_000), world)

    @Test
    fun http1() = every(ClientWorlds.http1).let { }

    @Test
    fun http2() = every(ClientWorlds.http2).let { }

    @Test
    fun view() = every(ClientWorlds.view).disagreements.forEach { println(it) }

    @Test
    fun silence() = every(ClientWorlds.silence).let { }
}
