package com.ditchoom.sansio.testkit.contract

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import kotlin.test.Test
import kotlin.test.assertFailsWith

class FailureTreeContractTest {
    @OptIn(ProtocolAuthor::class)
    private sealed interface Sample : Failure {
        val text: String

        data object Refused : Sample {
            override val text = "refused"
            override val kind get() = FailureKind.noConnection
        }

        data object Reset : Sample {
            override val text = "reset"
            override val kind get() = FailureKind.noConnection
        }

        data object Misuse : Sample {
            override val text = "misuse"
            override val kind get() = FailureKind.wrongCall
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
            override val leaves: List<Failure> = listOf(Sample.Refused, Sample.Reset, Sample.Misuse)

            override fun exceptionOf(leaf: Failure): Throwable = SampleException(leaf as Sample)

            override fun messageOf(leaf: Failure): String = (leaf as Sample).text
        }

    private fun bad(): FailureTreeContract =
        object : FailureTreeContract() {
            override val leaves: List<Failure> = listOf(Sample.Refused)

            override fun exceptionOf(leaf: Failure): Throwable = Exception()

            override fun messageOf(leaf: Failure): String = ""
        }

    @Test
    fun aConformingTreePasses() {
        val good = good()
        good.theTreeHasLeaves()
        good.everyLeafComesBackFromItsException()
        good.theMessageComesFromTheFailure()
    }

    @Test
    fun anExceptionThatDoesNotHandItsFailureBackIsCaught() {
        assertFailsWith<AssertionError> { bad().everyLeafComesBackFromItsException() }
    }
}
