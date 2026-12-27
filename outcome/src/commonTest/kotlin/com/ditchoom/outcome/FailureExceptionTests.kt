package com.ditchoom.outcome

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals

class FailureExceptionTests {
    private class Ours(
        override val failure: Failure,
    ) : Exception(),
        FailureException

    @Test
    fun anExceptionOfOursAnswersItsFailure() = assertEquals(FactsOf.Ours(End.PeerFinished), Ours(End.PeerFinished).failureFacts())

    @Test
    fun aForeignThrowableIsNotOurs() = assertEquals(FactsOf.NotOurs, IllegalStateException("x").failureFacts())

    @Test
    fun aCancellationIsNeverOurs() = assertEquals(FactsOf.NotOurs, CancellationException("x").failureFacts())
}
