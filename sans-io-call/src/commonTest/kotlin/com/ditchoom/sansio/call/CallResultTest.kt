package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class CallResultTest {
    /** What a caller writes: the kind first, with no `else`, and its protocol's own leaf where the fields matter. */
    private fun describe(result: Outcome<String?, Failure>): String =
        result.fold(
            ok = { "ok $it" },
            no = { failure ->
                when (failure.kind) {
                    is FailureKind.Offline, is FailureKind.NoConnection, is FailureKind.TooSlow, is FailureKind.Busy ->
                        "later/${if (failure is EchoFailure) leaf(failure) else failure}"
                    is FailureKind.Stopped -> "gone/$failure"
                    is FailureKind.NotSecure, is FailureKind.NeedsUser, is FailureKind.Declined, is FailureKind.PeerBroken,
                    is FailureKind.WrongCall, is FailureKind.Unexpected,
                    -> "never"
                }
            },
        )

    private fun leaf(failure: EchoFailure): String =
        when (failure) {
            EchoFailure.Busy -> "busy"
            EchoFailure.NotProcessed -> "not processed"
            EchoFailure.TooLarge -> "too large"
        }

    /** This layer's own failures: exhaustive too. */
    private fun mine(failure: CallFailure): String =
        when (failure) {
            RetryBudgetSpent -> "budget spent"
        }

    @Test
    fun aResultIsAValueOrATypedFailureAndBothBranchExhaustively() {
        assertEquals("ok hi", describe(CallResult.ok("hi").outcome()))
        assertEquals("ok null", describe(CallResult.ok(null).outcome()), "null is a value, not a failure")
        assertEquals("later/busy", describe(CallResult.failed(EchoFailure.Busy).outcome()))
        assertEquals("gone/${End.WeFinished}", describe(CallResult.failed(End.WeFinished).outcome()))
        assertEquals("never", describe(CallResult.failed(EchoFailure.TooLarge).outcome()))
        assertEquals("later/$RetryBudgetSpent", describe(CallResult.failed(RetryBudgetSpent).outcome()))
        assertEquals("budget spent", mine(RetryBudgetSpent))
    }

    @Test
    fun aValueThatIsItselfAFailureStaysAValue() {
        val busy = EchoFailure.Busy
        val r: CallResult<EchoFailure> = CallResult.ok(busy)
        assertSame(busy, r.fold({ it }, { error("not a failure") }))
        assertSame(busy, r.outcome().fold({ it }, { error("not a failure") }))
    }

    @Test
    fun bothCompareByWhatTheyHoldAndPrintIt() {
        val busy = EchoFailure.Busy
        assertEquals(CallResult.ok("a"), CallResult.ok("a"))
        assertEquals(CallResult.failed(busy), CallResult.failed(busy))
        assertNotEquals<CallResult<Any>>(CallResult.ok(busy), CallResult.failed(busy), "a value is never a failure")
        assertSame(CallResult.ok(Unit), CallResult.ok(Unit), "a success of Unit is shared")
        assertEquals("CallResult.ok(a)", CallResult.ok("a").toString())
        assertEquals("CallResult.failed($busy)", CallResult.failed(busy).toString())
    }
}
