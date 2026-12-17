package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pool's runs are attributable: a run a tracked factory took is named by the factory and the place it was taken until it
 * is given back, and the owners' runs always add up to the pool's own count of the same scan.
 */
class PoolOwnersTests {
    @Test
    fun aRunAFactoryHoldsIsNamedByItsFactoryAndItsPlaceUntilItIsGivenBack() {
        val factory = OwnedFactory.of("probe")
        val before = PoolOwners.snapshot()
        val held = factory.allocate(100.bytes)
        val during = PoolOwners.snapshot()
        val mine = during.takers.filter { (it.owner as PoolOwner.Taker).name == factory.name }
        assertEquals(1, mine.size, "the run the probe took is named by its factory: ${during.describe()}")
        assertTrue(
            mine
                .single()
                .live!!
                .site()
                .contains("PoolOwnersTests.aRunAFactoryHoldsIsNamedByItsFactoryAndItsPlaceUntilItIsGivenBack"),
            "the place it was taken is the test: ${mine.single().live!!.site()}",
        )
        assertEquals(before.total + 1, during.total, "one run more is out, and it is the probe's")
        assertTrue(during.describe().contains("by [${factory.name}]"), "a red names the owner: ${during.describe()}")
        held.freeIfNeeded()
        val after = PoolOwners.snapshot()
        assertEquals(
            0,
            after.takers.count {
                (it.owner as PoolOwner.Taker).name == factory.name
            },
            "given back, it is nobody's: ${after.describe()}",
        )
        assertEquals(before.total, after.total)
    }

    @Test
    fun theOwnersRunsAddUpToThePoolsOwnCount() {
        val factory = OwnedFactory.of("sum")
        val buffers = List(40) { factory.allocate(((it % 4) * 3000 + 100).bytes) }
        try {
            val now = PoolOwners.snapshot()
            assertEquals(now.total, now.held.size)
            assertEquals(now.total, now.byClass().values.sum(), "by class they add up")
            assertEquals(PoolRuns.rawOut(), now.total, "the owners' runs are the pool's own count of runs out: ${now.describe()}")
            assertEquals(40, now.takers.count { (it.owner as PoolOwner.Taker).name == factory.name })
        } finally {
            buffers.forEach { it.freeIfNeeded() }
        }
    }
}
