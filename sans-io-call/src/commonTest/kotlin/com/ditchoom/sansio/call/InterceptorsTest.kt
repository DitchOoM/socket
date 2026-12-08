package com.ditchoom.sansio.call

import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class InterceptorsTest {
    /** Records entry and exit around the rest of the chain. */
    private class Named(
        private val name: String,
        private val log: StringBuilder,
    ) : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            log.append("$name>")
            val r = attempt.run()
            log.append("<$name")
            return r
        }
    }

    /** Refuses without running the rest. */
    private object Breaker : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = CallResult.failed(Busy(BusyKind.Queue))
    }

    private val call = EchoCall(CallId(1), ReplaySafety.Safe)

    @Test
    fun noInterceptorIsTheAttemptItself() {
        assertSame<Attempt<*>>(call, Interceptors.None.wrap(call, call))
    }

    @Test
    fun interceptorsRunOutermostFirstAndTheBoundAttemptRunsPerCall() {
        val log = StringBuilder()
        val bound = Interceptors.of(Named("a", log), Named("b", log)).then(Named("c", log)).wrap(call, call)
        assertEquals("ok echo", Started { bound.run() }.value.fold({ "ok $it" }, { "failed" }))
        assertEquals("a>b>c><c<b<a", log.toString())
        log.clear()
        call.id = CallId(2)
        Started { bound.run() }.value
        assertEquals("a>b>c><c<b<a", log.toString(), "bound once, run again for the next call")
        assertEquals(2, call.runs)
    }

    @Test
    fun anInterceptorThatKnowsNothingOfTheProtocolAnswersAFailureOfItsOwn() {
        val bound = Interceptors.of(Breaker).wrap(call, call)
        val failure = Started { bound.run() }.value.fold({ error("ran") }, { it })
        assertEquals(BusyKind.Queue, (failure as Busy).what)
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
