@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode

/** A made-up protocol the tolerance tests run on: one relaxable rule and one that is not. */
internal sealed interface ToyViolation : Violation {
    override val at: FrameKind get() = FrameKind.None
    override val evidence: Evidence get() = Evidence.None
    override val spec: SpecRef get() = SpecRef("toy")

    /** Relaxable. */
    object Soft : ToyViolation, Tolerable<ToyViolation> {
        override val code: WireCode get() = ToyCode
        override val path: String get() = "Toy/Soft"

        override fun toString(): String = path
    }

    /** A security rule: no [Tolerable], so no config can name it. */
    object Hard : ToyViolation {
        override val code: WireCode get() = ToyCode
        override val path: String get() = "Toy/Hard"

        override fun toString(): String = path
    }
}

internal object ToyCode : WireCode {
    override val wire: Long get() = 1
    override val name: String get() = "TOY"
}

internal object ToyConformance : Conformance<ToyViolation> {
    override val protocol: String get() = "Toy"
    override val leaves: List<ToyViolation> = listOf(ToyViolation.Soft, ToyViolation.Hard)
}
