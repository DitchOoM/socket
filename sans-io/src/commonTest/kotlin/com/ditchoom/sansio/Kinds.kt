@file:OptIn(InternalOutcomeApi::class, ProtocolAuthor::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial

/** A protocol's own failure of [kind]. */
internal class OfKind(
    override val kind: FailureKind,
) : Failure {
    override fun toString(): String = "Failure/OfKind($kind)"
}

/** A protocol's answer to a dial that says [kind], and may be another one when somebody changed something. */
internal class AnswerOfKind(
    override val kind: FailureKind,
) : RefusedDial {
    override fun toString(): String = "Failure/AnswerOfKind($kind)"
}
