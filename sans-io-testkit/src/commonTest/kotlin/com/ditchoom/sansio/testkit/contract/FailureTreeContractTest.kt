package com.ditchoom.sansio.testkit.contract

import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureFacts
import kotlin.test.Test
import kotlin.test.assertFailsWith

class FailureTreeContractTest {
    private sealed interface Sample : FailureFacts {
        val text: String

        data object Refused : Sample {
            override val text = "refused"
            override val state = FailureFacts.State.NeverOpened
            override val cause = FailureFacts.Cause.Peer
            override val retry = FailureFacts.Retry.Transient
        }

        data object Reset : Sample {
            override val text = "reset"
            override val state = FailureFacts.State.Ended(Delivery.Undelivered.SentNoAck)
            override val cause = FailureFacts.Cause.Network
            override val retry = FailureFacts.Retry.OnNetworkChange
        }

        data object Misuse : Sample {
            override val text = "misuse"
            override val state = FailureFacts.State.StillUsable(Delivery.Undelivered.NotSent)
            override val cause = FailureFacts.Cause.Caller
            override val retry = FailureFacts.Retry.NotAsIs
        }
    }

    private class SampleException(
        override val failure: Sample,
    ) : Exception(),
        FailureException {
        override val message: String get() = failure.text
    }

    // Anonymous, so the test runner does not pick the contract's own tests up on a deliberately bad tree.
    private fun good(): FailureTreeContract =
        object : FailureTreeContract() {
            override val leaves: List<FailureFacts> = listOf(Sample.Refused, Sample.Reset, Sample.Misuse)

            override fun isOpenPhase(leaf: FailureFacts): Boolean = leaf == Sample.Refused

            override fun exceptionOf(leaf: FailureFacts): Throwable = SampleException(leaf as Sample)

            override fun messageOf(leaf: FailureFacts): String = (leaf as Sample).text
        }

    private data object RetriedCaller : FailureFacts {
        override val state = FailureFacts.State.StillUsable(Delivery.Undelivered.NotSent)
        override val cause = FailureFacts.Cause.Caller
        override val retry = FailureFacts.Retry.Transient
    }

    private data object OpenClaimedLate : FailureFacts {
        override val state = FailureFacts.State.NeverOpened
        override val cause = FailureFacts.Cause.Peer
        override val retry = FailureFacts.Retry.Transient
    }

    private fun bad(): FailureTreeContract =
        object : FailureTreeContract() {
            override val leaves: List<FailureFacts> = listOf(RetriedCaller, OpenClaimedLate)

            override fun isOpenPhase(leaf: FailureFacts): Boolean = false

            override fun exceptionOf(leaf: FailureFacts): Throwable = Exception()

            override fun messageOf(leaf: FailureFacts): String = ""
        }

    @Test
    fun aConformingTreePasses() {
        val good = good()
        good.theTreeHasLeaves()
        good.everyLeafHasFactsThroughItsException()
        good.callerAndDefectAreNeverRetriedAsTheyAre()
        good.neverOpenedIsOnlyForOpenPhaseLeaves()
        good.theMessageComesFromTheFailure()
    }

    @Test
    fun aRetriedCallerFailureIsCaught() {
        assertFailsWith<AssertionError> { bad().callerAndDefectAreNeverRetriedAsTheyAre() }
    }

    @Test
    fun aNeverOpenedLeafOutsideTheOpenPhaseIsCaught() {
        assertFailsWith<AssertionError> { bad().neverOpenedIsOnlyForOpenPhaseLeaves() }
    }

    @Test
    fun anExceptionThatDoesNotHandItsFailureBackIsCaught() {
        assertFailsWith<AssertionError> { bad().everyLeafHasFactsThroughItsException() }
    }
}
