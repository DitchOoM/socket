package com.ditchoom.sansio.call

import com.ditchoom.sansio.FailureKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class AroundsTest {
    /** Records entry and exit around the rest of the chain. */
    private class Named(
        private val name: String,
        private val log: StringBuilder,
    ) : Around {
        override suspend fun <R, F : Any> around(
            call: CallInfo,
            attempt: Attempt<R, F>,
        ): CallResult<R, F> {
            log.append("$name>")
            val r = attempt.run()
            log.append("<$name")
            return r
        }
    }

    /** Answers its protocol's own refusal without running the rest. */
    private object Breaker : Around {
        override suspend fun <R, F : Any> around(
            call: CallInfo,
            attempt: Attempt<R, F>,
        ): CallResult<R, F> = CallResult.failed(attempt.failure(FailureKind.Busy))
    }

    private val call = EchoCall(CallId(1), ReplaySafety.Safe)

    @Test
    fun noInterceptorIsTheAttemptItself() {
        assertSame<Attempt<*, *>>(call, Arounds.None.wrap(call, call))
    }

    @Test
    fun interceptorsRunOutermostFirstAndTheBoundAttemptRunsPerCall() {
        val log = StringBuilder()
        val bound = Arounds.of(Named("a", log), Named("b", log)).then(Named("c", log)).wrap(call, call)
        assertEquals("ok echo", Started { bound.run() }.value.fold({ "ok $it" }, { "failed" }))
        assertEquals("a>b>c><c<b<a", log.toString())
        log.clear()
        call.id = CallId(2)
        Started { bound.run() }.value
        assertEquals("a>b>c><c<b<a", log.toString(), "bound once, run again for the next call")
        assertEquals(2, call.runs)
    }

    @Test
    fun anInterceptorAnswersInTheProtocolsOwnFailureType() {
        val bound = Arounds.of(Breaker).wrap(call, call)
        val failure = Started { bound.run() }.value.fold({ error("ran") }, { it })
        assertEquals(FailureKind.Busy, (failure as EchoFailure.Refused).kind)
        assertEquals(0, call.runs)
    }

    @Test
    fun stepsEditAHeadAndTapsOnlySeeIt() {
        val head = StringBuilder("topic")
        val steps = arrayOf(Step<StringBuilder> { h, c -> h.append("/${c.id.raw}") }, Step<CharSequence> { _, _ -> })
        steps.forEach { it.apply(head, call) }
        val seen = ArrayList<String>()
        Tap<CharSequence> { m, _ -> seen += m.toString() }.see(head, call)
        assertEquals("topic/1", head.toString())
        assertEquals(listOf("topic/1"), seen)
    }
}
