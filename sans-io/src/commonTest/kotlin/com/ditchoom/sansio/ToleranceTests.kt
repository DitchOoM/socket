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
        assertEquals(0, seen.size)

        val lenient = PeerRules(Tolerance.none<ToyViolation>().tolerate(ToyViolation.Soft), watch, at)
        assertTrue(lenient.tolerated(ToyViolation.Soft))
        val fact = seen.single() as PeerRuleTolerated
        assertSame(ToyViolation.Soft, fact.rule)
        assertEquals(at, fact.at)
        assertEquals(Level.Warning, fact.level)
    }
}

/*
 * What does not compile (the point of Tolerable). A negative compile sample cannot be a test; this one was compiled once
 * and the compiler said:
 *
 *   Tolerance.none<ToyViolation>().tolerate(ToyViolation.Hard)
 *     Argument type mismatch: actual type is 'ToyViolation.Hard', but 'Tolerable<ToyViolation> & Violation' was expected.
 *
 * and a leaf of another protocol (`Tolerance.none<OtherViolation>().tolerate(ToyViolation.Soft)`) is the same mismatch:
 * `Soft` is `Tolerable<ToyViolation>`, not `Tolerable<OtherViolation>`.
 */
