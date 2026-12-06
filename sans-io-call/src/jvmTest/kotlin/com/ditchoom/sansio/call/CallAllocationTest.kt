package com.ditchoom.sansio.call

import com.ditchoom.sansio.FailureKind
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The call path's allocation gates (design D18, D19): bytes allocated per call, measured inside one coroutine over
 * [CALLS] calls that do not suspend. Each round is measured on its own and the smallest counts (a JIT compile request's
 * one-off string resolution lands in one round; a per-call allocation shows in all). Run also with
 * `-XX:TieredStopAtLevel=1`: a gate that passes only through C2's escape analysis is not a gate.
 */
class CallAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** An interceptor whose last act is the rest of the chain. */
    private object Tail : Around {
        override suspend fun <R, F : Any> around(
            call: CallInfo,
            attempt: Attempt<R, F>,
        ): CallResult<R, F> = attempt.run()
    }

    /** An interceptor with work after the rest of the chain: a coroutine frame per call. */
    private class Counting : Around {
        var answered = 0L

        override suspend fun <R, F : Any> around(
            call: CallInfo,
            attempt: Attempt<R, F>,
        ): CallResult<R, F> {
            val r = attempt.run()
            answered++
            return r
        }
    }

    /** The terminal attempt of a pooled exchange answering a value it already holds. */
    private class Exchange :
        CallInfo,
        Attempt<String, EchoFailure> {
        override var id: CallId = CallId(0)
        override val replay: ReplaySafety get() = ReplaySafety.Safe
        override val resume: Resume get() = Resume.FromStart
        val head = StringBuilder(64)

        override suspend fun run(): CallResult<String, EchoFailure> = CallResult.ok(ANSWER)

        override fun failure(kind: FailureKind): EchoFailure = EchoFailure.Refused(kind)
    }

    private val steps =
        arrayOf(
            Step<StringBuilder> { h, _ -> h.setLength(0) },
            Step<StringBuilder> { h, _ -> h.append('t') },
            Step<StringBuilder> { h, c -> h.append(c.id.raw) },
        )

    /** Bytes per call of [bound], the smallest of [ROUNDS] rounds. */
    private fun perCall(
        exchange: Exchange,
        bound: Attempt<String, EchoFailure>,
    ): Long {
        var best = Long.MAX_VALUE
        var sink = 0L
        suspend {
            repeat(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                for (i in 0 until CALLS) {
                    exchange.id = CallId(i.toLong())
                    for (s in steps) s.apply(exchange.head, exchange)
                    sink += bound.run().fold({ it.length }, { -1 })
                }
                val after = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                best = minOf(best, (after - before) / CALLS)
            }
        }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        check(sink != 0L)
        return best
    }

    private fun chain(vararg arounds: Around): Long {
        val exchange = Exchange()
        val bound =
            if (arounds.isEmpty()) {
                Arounds.None.wrap(
                    exchange,
                    exchange,
                )
            } else {
                Arounds.of(arounds[0], *arounds.copyOfRange(1, arounds.size)).wrap(exchange, exchange)
            }
        repeat(WARMUPS) { perCall(exchange, bound) }
        return perCall(exchange, bound)
    }

    @Test
    fun aCallWithNoInterceptorAndThreeStepsAllocatesNothing() {
        assertEquals(0, chain(), "the bound attempt of a pooled exchange, three steps, a CallResult success")
    }

    /**
     * Kotlin compiles no suspend call returning a value class as a tail call, so each interceptor layer costs two
     * coroutine frames per call (the chain's link and the interceptor's own), 88 B with C1, whether or not the
     * interceptor does work after the rest of the chain. C2's escape analysis removes some when the chain inlines (so
     * the C2 numbers vary, 0 to 88 B); the C1 run is the bound.
     */
    @Test
    fun eachInterceptorCostsAtMostTwoFramesPerCall() {
        val tail1 = chain(Tail)
        val tail3 = chain(Tail, Tail, Tail)
        val work1 = chain(Counting())
        val work3 = chain(Counting(), Counting(), Counting())
        println(
            "D18 B/call (${System.getProperty(
                "java.vm.name",
            )} ${jit()}): tail 1 -> $tail1, tail 3 -> $tail3, work-after 1 -> $work1, work-after 3 -> $work3",
        )
        assertTrue(tail1 <= FRAME_BOUND && work1 <= FRAME_BOUND, "one layer: $tail1 / $work1 B")
        assertTrue(tail3 <= 3 * FRAME_BOUND && work3 <= 3 * FRAME_BOUND, "three layers: $tail3 / $work3 B")
    }

    private fun jit(): String =
        if (ManagementFactory.getRuntimeMXBean().inputArguments.any { it.startsWith("-XX:TieredStopAtLevel=1") }) "C1" else "C2"

    @Test
    fun takenAndReceivedValueCostWhatTheirShapeSays() {
        var best = Long.MAX_VALUE
        var sink = 0
        repeat(WARMUPS + ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            for (i in 0 until CALLS) {
                val sent: Sent<Nothing> = Sent.Taken
                if (sent === Sent.Taken) sink++
            }
            best = minOf(best, threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before)
        }
        assertEquals(0, best / CALLS, "Sent.Taken allocates nothing")
        var received = Long.MAX_VALUE
        repeat(WARMUPS + ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            for (i in 0 until CALLS) sink += (received(i) as Received.Value).value
            received = minOf(received, (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before) / CALLS)
        }
        println("D19: Received.Value B/receive: $received")
        assertTrue(received <= VALUE_BOUND, "one holder per receive: $received B")
        check(sink != 0)
    }

    private fun received(i: Int): Received<Int, Nothing> = Received.Value(i and 1)

    private companion object {
        const val ANSWER = "answer"
        const val CALLS = 100_000
        const val ROUNDS = 8
        const val WARMUPS = 20
        const val FRAME_BOUND = 96L
        const val VALUE_BOUND = 32L
    }
}
