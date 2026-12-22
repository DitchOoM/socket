package com.ditchoom.http.client

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The range of each number a client's settings take: its ends are taken, and the first value past one is refused by name. */
class SettingRangesTest {
    private fun refused(
        setting: String,
        given: String,
        set: () -> Any,
    ) {
        val why = assertFailsWith<HttpSettingOutOfRange>(setting) { set().let { } }
        assertEquals(setting, why.setting)
        assertEquals(given, why.given)
        assertTrue(setting in why.toString() && given in why.toString() && why.allowed in why.toString(), "$why")
    }

    @Test
    fun eachSettingTakesItsRangeAndNamesItselfWhenItRefuses() {
        val pool = PoolLimits.Default
        assertEquals(1.nanoseconds, Lifetime.Bounded.of(1.nanoseconds).lifetime)
        refused("Lifetime.Bounded", "0s") { Lifetime.Bounded.of(Duration.ZERO) }
        assertEquals(1, pool.withMaxConnections(1).maxConnections)
        refused("PoolLimits.maxConnections", "0") { pool.withMaxConnections(0) }
        assertEquals(Duration.ZERO, pool.withIdleFor(Duration.ZERO).idleFor)
        assertEquals(Duration.INFINITE, pool.withIdleFor(Duration.INFINITE).idleFor)
        refused("PoolLimits.idleFor", "-1ns") { pool.withIdleFor((-1).nanoseconds) }
        val settings = HttpSettings.Default
        assertEquals(0.bytes, settings.withMaxContentBytes(0.bytes).maxContentBytes)
        assertEquals(Int.MAX_VALUE.bytes, settings.withMaxContentBytes(Int.MAX_VALUE.bytes).maxContentBytes)
        refused(
            "HttpSettings.maxContentBytes",
            "${(Int.MAX_VALUE + 1L).bytes}",
        ) { settings.withMaxContentBytes((Int.MAX_VALUE + 1L).bytes) }
        assertEquals(1.bytes, settings.withHeldBytes(1.bytes).heldBytes)
        refused("HttpSettings.heldBytes", "${0.bytes}") { settings.withHeldBytes(0.bytes) }
    }

    @Test
    fun theSettersKeepTheRestOfTheLimits() {
        val limits = PoolLimits.Default.withMaxConnections(2).withIdleFor(5.seconds)
        assertEquals(2, limits.maxConnections)
        assertEquals(5.seconds, limits.idleFor)
        assertEquals(PoolLimits.Default.wait, limits.wait)
    }
}
