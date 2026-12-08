package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class CallResultTest {
    /** What a caller writes: no `else` at either level. */
    private fun describe(result: Outcome<String?>): String =
        result.fold(
            ok = { "ok $it" },
            no = { failure ->
                when (failure) {
                    is Unavailable -> "later/${if (failure is EchoUnavailable) leaf(failure) else failure}"
                    is End -> "gone/$failure"
                    is Rejected -> "never"
                }
            },
        )

    private fun leaf(failure: EchoUnavailable): String =
        when (failure) {
            EchoUnavailable.Busy -> "busy"
            EchoUnavailable.NotProcessed -> "not processed"
        }

    /** This layer's own failures: exhaustive too. */
    private fun mine(failure: CallUnavailable): String =
        when (failure) {
            RetryBudgetSpent -> "budget spent"
        }

    @Test
    fun aResultIsAValueOrATypedFailureAndBothBranchExhaustively() {
        assertEquals("ok hi", describe(CallResult.ok("hi").outcome()))
        assertEquals("ok null", describe(CallResult.ok(null).outcome()), "null is a value, not a failure")
        assertEquals("later/busy", describe(CallResult.failed(EchoUnavailable.Busy).outcome()))
        assertEquals("gone/${End.WeFinished}", describe(CallResult.failed(End.WeFinished).outcome()))
        assertEquals("never", describe(CallResult.failed(EchoRejected.TooLarge).outcome()))
        assertEquals("later/$RetryBudgetSpent", describe(CallResult.failed(RetryBudgetSpent).outcome()))
        assertEquals("budget spent", mine(RetryBudgetSpent))
    }

    @Test
    fun aValueThatIsItselfAFailureStaysAValue() {
        val busy = EchoUnavailable.Busy
        val r: CallResult<EchoUnavailable> = CallResult.ok(busy)
        assertSame(busy, r.fold({ it }, { error("not a failure") }))
        assertSame(busy, r.outcome().fold({ it }, { error("not a failure") }))
    }

    @Test
    fun bothCompareByWhatTheyHoldAndPrintIt() {
        val busy = EchoUnavailable.Busy
        assertEquals(CallResult.ok("a"), CallResult.ok("a"))
        assertEquals(CallResult.failed(busy), CallResult.failed(busy))
        assertNotEquals<CallResult<Any>>(CallResult.ok(busy), CallResult.failed(busy), "a value is never a failure")
        assertSame(CallResult.ok(Unit), CallResult.ok(Unit), "a success of Unit is shared")
        assertEquals("CallResult.ok(a)", CallResult.ok("a").toString())
        assertEquals("CallResult.failed($busy)", CallResult.failed(busy).toString())
    }

    @Test
    fun aHandlerFailureCarriesTheThrowableButNeverACancellation() {
        val boom = IllegalStateException("boom")
        assertSame(boom, HandlerFailed(boom).cause)
        val cancel = CancellationException("stop")
        assertSame(cancel, assertFailsWith<CancellationIsNotAFailure> { HandlerFailed(cancel) }.cancellation)
    }
}
