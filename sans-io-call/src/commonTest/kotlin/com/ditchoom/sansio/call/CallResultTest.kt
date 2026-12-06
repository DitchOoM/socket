package com.ditchoom.sansio.call

import com.ditchoom.sansio.End
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class CallResultTest {
    private class Named(
        val name: String,
    ) {
        override fun toString(): String = name
    }

    private fun describe(result: CallResult<String?, EchoFailure>): String =
        result.fold(
            ok = { "ok $it" },
            failed = { failure ->
                // Coarse: the three groups, exhaustive for any failure.
                val group =
                    when (failure) {
                        is Failure.Unavailable -> "later"
                        is Failure.Closed -> "gone"
                        is Failure.Rejected -> "never"
                    }
                // Detailed: the protocol's own sealed leaves, exhaustive too.
                val leaf =
                    when (failure) {
                        is EchoFailure.Busy -> "busy"
                        is EchoFailure.NotProcessed -> "not processed"
                        is EchoFailure.Closed -> "closed"
                        is EchoFailure.TooLarge -> "too large"
                        is EchoFailure.Refused -> "refused ${failure.kind}"
                    }
                "$group/$leaf"
            },
        )

    @Test
    fun aResultIsAValueOrATypedFailureAndBothBranchExhaustively() {
        assertEquals("ok hi", describe(CallResult.ok("hi")))
        assertEquals("ok null", describe(CallResult.ok(null)), "null is a value, not a failure")
        assertEquals("later/busy", describe(CallResult.failed(EchoFailure.Busy())))
        assertEquals("gone/closed", describe(CallResult.failed(EchoFailure.Closed(End.ByUs.Finished))))
        assertEquals("never/too large", describe(CallResult.failed(EchoFailure.TooLarge())))
        assertEquals(
            "later/refused RetryBudgetExhausted",
            describe(CallResult.failed(EchoFailure.Refused(FailureKind.RetryBudgetExhausted))),
        )
    }

    @Test
    fun aValueThatIsItselfAFailureStaysAValue() {
        val busy = EchoFailure.Busy()
        val r: CallResult<EchoFailure, EchoFailure> = CallResult.ok(busy)
        assertSame(busy, r.fold({ it }, { error("not a failure") }))
    }

    private val named = Named("F")

    @Test
    fun bothCompareByWhatTheyHoldAndPrintIt() {
        assertEquals(CallResult.ok("a"), CallResult.ok("a"))
        assertEquals<CallResult<Nothing, Named>>(CallResult.failed(named), CallResult.failed(named))
        assertNotEquals<CallResult<Any, Any>>(CallResult.ok(named), CallResult.failed(named), "a value is never a failure")
        assertSame(CallResult.ok(Unit), CallResult.ok(Unit), "a success of Unit is shared")
        assertEquals("CallResult.ok(a)", CallResult.ok("a").toString())
        assertEquals("CallResult.failed(F)", CallResult.failed(Named("F")).toString())
    }

    @Test
    fun theThrowingFormIsTheProtocolsCallExceptionWithTheSameFailure() {
        // Every leaf is a Failure, but the sealed type cannot say so (Failure is sealed to sans-io): one cast.
        class EchoException(
            val echo: EchoFailure,
        ) : CallException() {
            override val failure: com.ditchoom.sansio.Failure get() = echo as com.ditchoom.sansio.Failure
        }

        val r: CallResult<String, EchoFailure> = CallResult.failed(EchoFailure.TooLarge())
        val thrown = assertFailsWith<EchoException> { r.fold({ it }, { throw EchoException(it) }) }
        assertEquals(FailureKind.LimitExceeded, thrown.failure.kind)
        assertEquals(FailureKind.LimitExceeded, thrown.echo.kind)
    }

    @Test
    fun aHandlerFailureCarriesTheThrowableButNeverACancellation() {
        val boom = IllegalStateException("boom")
        assertSame(boom, HandlerFailed(boom).cause)
        assertEquals(FailureKind.HandlerFailed, HandlerFailed(boom).kind)
        val cancel = CancellationException("stop")
        assertSame(cancel, assertFailsWith<CancellationIsNotAFailure> { HandlerFailed(cancel) }.cancellation)
    }
}
