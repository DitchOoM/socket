@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToleranceTests {
    @Test
    fun strictByDefault() {
        val none = Tolerance.none<ToyViolation>()
        assertFalse(none.allows(ToyViolation.Soft))
        assertFalse(none.allows(ToyViolation.Hard))
        assertSame(none, none + Tolerance.none())
        assertTrue(
            PeerPolicy
                .strict<ToyViolation>()
                .tolerance.leaves
                .isEmpty(),
        )
        assertSame(Observer.None, PeerPolicy.strict<ToyViolation>().observer)
    }

    @Test
    fun aToleratedLeafIsAllowedAndOthersAreNot() {
        val t = Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft)
        assertTrue(t.allows(ToyViolation.Soft))
        assertFalse(t.allows(ToyViolation.Hard))
        assertSame(t, t.tolerate(ToyViolation.Soft), "tolerating twice is the same set")
        assertSame(t, t + Tolerance.none())
        assertSame(t, Tolerance.none<ToyViolation>() + t)
    }

    @Test
    fun conformanceNamesTheRelaxableLeavesOnly() {
        assertEquals(listOf<ToyViolation>(ToyViolation.Soft), ToyConformance.tolerable)
        assertEquals(
            ToyConformance.leaves.size,
            ToyConformance.leaves
                .map { it.path }
                .toSet()
                .size,
            "paths are unique",
        )
    }

    @Test
    fun aToleratedRuleIsToldToTheObserverAndStrictIsNot() {
        val seen = ArrayList<Observed>()
        val watch = Watch.of({ e -> seen.add(e) }, { lane -> lane.drain() })
        val at = Where.Link("toy#1")
        val strict = PeerRules<ToyViolation>(Tolerance.none(), watch, at)
        assertFalse(strict.tolerated(ToyViolation.Soft))
        assertFalse(strict.tolerated(ToyViolation.Soft) { Shown("never built") })
        assertEquals(0, seen.size)

        val lenient = PeerRules(Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft), watch, at)
        assertTrue(lenient.tolerated(ToyViolation.Soft))
        val bare = seen.single() as PeerRuleTolerated
        assertSame(ToyViolation.Soft, bare.rule)
        assertEquals(at, bare.at)
        assertEquals(Level.Warning, bare.level)
        assertEquals(Shown(""), bare.detail)

        seen.clear()
        assertTrue(lenient.tolerated(ToyViolation.Soft) { Shown("id 7") })
        assertEquals(Shown("id 7"), (seen.single() as PeerRuleTolerated).detail)
    }

    @Test
    fun theDetailIsBuiltOnlyWhenSomeoneWatches() {
        var built = 0
        val quiet = PeerRules(Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft), Watch.Off, Where.Delivery)
        assertTrue(quiet.tolerated(ToyViolation.Soft) { Shown(built++.toString()) })
        assertEquals(0, built)
    }

    @Test
    fun aPolicyIsOneSlotThatComposes() {
        val seen = ArrayList<Observed>()
        val first = Observer { seen.add(it) }
        val policy = PeerPolicy.strict<ToyViolation>().tolerate(ToyViolation.Soft).withObserver(first)
        assertTrue(policy.tolerance.allows(ToyViolation.Soft))
        val rules = policy.rules(Where.Link("toy#2")) { lane -> lane.drain() }
        assertTrue(rules.tolerated(ToyViolation.Soft) { Shown("x") })
        assertEquals(1, seen.size)
        assertSame(first, PeerPolicy.strict<ToyViolation>().withObserver(first).observer)
    }
}
