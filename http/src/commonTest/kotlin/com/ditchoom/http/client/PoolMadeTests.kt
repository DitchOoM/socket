package com.ditchoom.http.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The checked factories of the pool settings: every refusal case, and the boundary of each. */
class PoolMadeTests {
    @Test
    fun aLifetimeIsPositive() {
        assertEquals(1.nanoseconds, assertIs<Lifetime.Bounded.Made.Ok>(Lifetime.Bounded.of(1.nanoseconds)).bounded.lifetime)
        for (given in listOf(Duration.ZERO, (-1).seconds)) {
            assertEquals(given, assertIs<Lifetime.Bounded.Made.NotPositive>(Lifetime.Bounded.of(given)).given)
        }
    }

    @Test
    fun aConnectionCountIsOneOrMore() {
        assertEquals(1, assertIs<PoolConnections.Made.Ok>(PoolConnections.of(1)).connections.count)
        for (given in listOf(0, -1)) assertEquals(given, assertIs<PoolConnections.Made.BelowOne>(PoolConnections.of(given)).given)
    }

    @Test
    fun anIdleTimeIsZeroOrMoreAndNeverNegative() {
        assertEquals(Duration.ZERO, assertIs<PoolIdle.Made.Ok>(PoolIdle.of(Duration.ZERO)).idle.duration)
        assertEquals(Duration.INFINITE, assertIs<PoolIdle.Made.Ok>(PoolIdle.of(Duration.INFINITE)).idle.duration)
        assertEquals((-1).nanoseconds, assertIs<PoolIdle.Made.Negative>(PoolIdle.of((-1).nanoseconds)).given)
    }

    @Test
    fun theSettersKeepTheRestOfTheLimits() {
        val limits =
            PoolLimits.Default
                .withMaxConnections(assertIs<PoolConnections.Made.Ok>(PoolConnections.of(2)).connections)
                .withIdleFor(assertIs<PoolIdle.Made.Ok>(PoolIdle.of(5.seconds)).idle)
        assertEquals(2, limits.maxConnections)
        assertEquals(5.seconds, limits.idleFor)
        assertEquals(PoolLimits.Default.wait, limits.wait)
    }
}
