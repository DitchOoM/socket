@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ToleranceLedgerTest {
    private interface Leaf : Violation {
        override val at: FrameKind get() = FrameKind.None
        override val evidence: Evidence get() = Evidence.None
        override val spec: SpecRef get() = SpecRef("toy")
        override val code: WireCode get() = Code
    }

    private interface Relaxable :
        Leaf,
        Tolerable<Leaf>

    private object Code : WireCode {
        override val wire: Long get() = 1
        override val name: String get() = "TOY"
    }

    private object Soft : Relaxable {
        override val path: String get() = "Toy/Soft"
    }

    private object Hard : Leaf {
        override val path: String get() = "Toy/Hard"
    }

    private object Toy : Conformance<Leaf> {
        override val protocol: String get() = "Toy"
        override val leaves: List<Leaf> = listOf(Soft, Hard)
    }

    @Test
    fun aRelaxableLeafWithItsRowAndAStrictDefaultPasses() {
        checkToleranceLedger(Toy, listOf(Soft), PeerPolicy.strict())
    }

    @Test
    fun aRelaxableLeafWithoutALenientRowFails() {
        val failure = assertFailsWith<AssertionError> { checkToleranceLedger(Toy, emptyList(), PeerPolicy.strict()) }
        assertTrue("Toy/Soft is Tolerable but no lenient row" in failure.message.orEmpty())
    }

    @Test
    fun aLenientRowForAHardLeafFails() {
        val failure = assertFailsWith<AssertionError> { checkToleranceLedger(Toy, listOf(Soft, Hard), PeerPolicy.strict()) }
        assertTrue("Toy/Hard has a lenient row but is not Tolerable" in failure.message.orEmpty())
    }

    @Test
    fun aDefaultThatToleratesFails() {
        val lenient = PeerPolicy.strict<Leaf>().tolerate(Soft)
        val failure = assertFailsWith<AssertionError> { checkToleranceLedger(Toy, listOf(Soft), lenient) }
        assertTrue("the default tolerates" in failure.message.orEmpty())
    }
}
