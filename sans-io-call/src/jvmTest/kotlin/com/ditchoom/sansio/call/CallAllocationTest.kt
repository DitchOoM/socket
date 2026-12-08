package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
    private object Tail : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = attempt.run()
    }

    /** An interceptor with work after the rest of the chain: a coroutine frame per call. */
    private class Counting : Interceptor {
        var answered = 0L

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            val r = attempt.run()
            answered++
            return r
        }
    }

    /** The terminal attempt of a pooled exchange answering a value it already holds. */
    private class Exchange :
        CallInfo,
        Attempt<String> {
        override var id: CallId = CallId(0)
        override val replay: ReplaySafety get() = ReplaySafety.Safe
        override val resume: Resume get() = Resume.FromStart
        val head = StringBuilder(64)

        override suspend fun run(): CallResult<String> = CallResult.ok(ANSWER)

        override fun repeat(why: Failure): Repeat = Repeat.Never
    }

    /** As [Exchange], answering `Unit`: the shared success. */
    private class UnitExchange :
        CallInfo,
        Attempt<Unit> {
        override var id: CallId = CallId(0)
        override val replay: ReplaySafety get() = ReplaySafety.Safe
        override val resume: Resume get() = Resume.FromStart

        override suspend fun run(): CallResult<Unit> = CallResult.ok(Unit)

        override fun repeat(why: Failure): Repeat = Repeat.Never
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
        bound: Attempt<String>,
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

    private fun chain(vararg interceptors: Interceptor): Long {
        val exchange = Exchange()
        val bound =
            if (interceptors.isEmpty()) {
                Interceptors.None.wrap(
                    exchange,
                    exchange,
                )
            } else {
                Interceptors.of(interceptors[0], *interceptors.copyOfRange(1, interceptors.size)).wrap(exchange, exchange)
            }
        repeat(WARMUPS) { perCall(exchange, bound) }
        return perCall(exchange, bound)
    }

    @Test
    fun aCallWithNoInterceptorAndThreeStepsAllocatesOnlyItsResult() {
        val bytes = chain()
        println("D18 B/call (${jit()}): no interceptor -> $bytes")
        assertTrue(bytes <= RESULT_BYTES, "the bound attempt of a pooled exchange, three steps, one CallResult: $bytes B")
    }

    @Test
    fun aSuccessOfUnitIsSharedAndAllocatesNothing() {
        val exchange = UnitExchange()
        var best = Long.MAX_VALUE
        var sink = 0L
        suspend {
            repeat(WARMUPS + ROUNDS) {
                val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                for (i in 0 until CALLS) {
                    exchange.id = CallId(i.toLong())
                    sink += exchange.run().fold({ 1 }, { -1 })
                }
                best = minOf(best, (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before) / CALLS)
            }
        }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        check(sink != 0L)
        assertEquals(0, best, "CallResult.ok(Unit) B/call")
    }

    /**
     * An interceptor whose last act is the rest of the chain is a tail call: no frame, so a chain of them allocates
     * the call's one result and nothing per layer, with C1 as with C2 (a value-class result broke the tail call, 88 B a
     * layer). An interceptor with work after the rest keeps one coroutine frame per call.
     */
    @Test
    fun aTailInterceptorAddsNothingAndOneWithWorkAfterAddsOneFrame() {
        val tail = intArrayOf(1, 3, 5).associateWith { n -> chain(*Array<Interceptor>(n) { Tail }) }
        val work = intArrayOf(1, 3, 5).associateWith { n -> chain(*Array<Interceptor>(n) { Counting() }) }
        println("D18 B/call (${System.getProperty("java.vm.name")} ${jit()}): tail $tail, work-after $work")
        for ((n, bytes) in tail) assertTrue(bytes <= RESULT_BYTES, "$n tail layers: $bytes B, more than the one result")
        for ((n, bytes) in work) assertTrue(bytes <= RESULT_BYTES + n * FRAME_BOUND, "$n work-after layers: $bytes B")
    }

    private fun jit(): String =
        if (ManagementFactory.getRuntimeMXBean().inputArguments.any { it.startsWith("-XX:TieredStopAtLevel=1") }) "C1" else "C2"

    @Test
    fun aSendTakenAllocatesNothingAndAValueReceivedNoMoreThanItsBox() {
        var best = Long.MAX_VALUE
        var sink = 0
        repeat(WARMUPS + ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            for (i in 0 until CALLS) {
                sink += sent().fold({ 1 }, { 0 })
            }
            best = minOf(best, threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before)
        }
        assertEquals(0, best / CALLS, "a send taken allocates nothing")
        var received = Long.MAX_VALUE
        repeat(WARMUPS + ROUNDS) {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
            for (i in 0 until CALLS) sink += received(i).fold({ it }, { 0 })
            received = minOf(received, (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before) / CALLS)
        }
        println("D19: B/receive: $received")
        assertTrue(received <= VALUE_BOUND, "no holder per receive: $received B")
        check(sink != 0)
    }

    private fun sent(): Outcome<Unit> = Outcome.Ok

    private fun received(i: Int): Outcome<Int> = Outcome.ok(i and 1)

    /** A stream handing the same message to its receiver [CALLS] times, then finished. */
    private class Repeating : ReceiveStream<String> {
        override val state: StateFlow<StreamState> = MutableStateFlow(StreamState.Open)

        override suspend fun receiveEach(each: FlowCollector<String>): End {
            for (i in 0 until CALLS) each.emit(ANSWER)
            return End.WeFinished
        }

        override suspend fun <R> receive(block: suspend (String) -> R): Outcome<R> = Outcome.ok(block(ANSWER))
    }

    /**
     * The common style, a lambda passed to [ReceiveStream.receiveEach], allocates nothing per message with C1 as with
     * C2: a suspend lambda allocated its frame on every call under C1 (40 B); a [FlowCollector] lambda does not.
     */
    @Test
    fun receiveEachWithALambdaAllocatesNothingPerMessage() {
        val stream = Repeating()
        var best = Long.MAX_VALUE
        var sink = 0L
        suspend {
            repeat(WARMUPS + ROUNDS) {
                val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                stream.receiveEach { sink += it.length }
                best = minOf(best, (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before) / CALLS)
            }
        }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        check(sink != 0L)
        println("receiveEach B/message (${jit()}): lambda handler -> $best")
        assertEquals(0, best, "receiveEach with a lambda, B/message")
    }

    private companion object {
        const val ANSWER = "answer"
        const val CALLS = 100_000
        const val ROUNDS = 8
        const val WARMUPS = 20
        const val RESULT_BYTES = 16L
        const val FRAME_BOUND = 48L
        const val VALUE_BOUND = 32L
    }
}
