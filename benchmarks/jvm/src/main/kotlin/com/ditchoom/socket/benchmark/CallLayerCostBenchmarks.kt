@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.socket.benchmark

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallId
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Resume
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.jvm.JvmInline

// What an Interceptor layer costs per call. "class" is the shipped CallResult (a sealed class: a pass-through layer is a
// tail call); "value" is the @JvmInline value class it replaced, kept here as the baseline (the Val* types: the same
// Interceptor/Attempt/Layer shapes, only the result type differs). "tail" layers end in the rest of the chain; "work"
// layers do something after it. answer=unit answers the shared success of Unit (no holder in the "class" arm).
// Run from the JMH jar with -prof gc; B/op is gc.alloc.rate.norm.

private const val CALLS = 1000
private const val ANSWER = "answer"

// ── the value-class baseline ────────────────────────────────────────────────────────────────────────────

@JvmInline
private value class ValResult<out T>(
    val raw: Any,
) {
    class Failed(
        val failure: Any,
    )

    object NullValue

    inline fun <R> fold(
        ok: (T) -> R,
        failed: (Failure) -> R,
    ): R =
        if (raw is Failed) {
            @Suppress("UNCHECKED_CAST")
            failed(raw.failure as Failure)
        } else {
            @Suppress("UNCHECKED_CAST")
            ok((if (raw === NullValue) null else raw) as T)
        }

    companion object {
        fun <T> ok(value: T): ValResult<T> = ValResult(value ?: NullValue)
    }
}

private interface ValInterceptor {
    suspend fun <R> intercept(
        call: CallInfo,
        attempt: ValAttempt<R>,
    ): ValResult<R>
}

private interface ValAttempt<out R> {
    suspend fun run(): ValResult<R>

    fun repeat(why: Failure): Repeat
}

private class ValLayer<R>(
    private val interceptor: ValInterceptor,
    private val call: CallInfo,
    private val next: ValAttempt<R>,
    private val terminal: ValAttempt<R>,
) : ValAttempt<R> {
    override suspend fun run(): ValResult<R> = interceptor.intercept(call, next)

    override fun repeat(why: Failure): Repeat = terminal.repeat(why)
}

private object ValTail : ValInterceptor {
    override suspend fun <R> intercept(
        call: CallInfo,
        attempt: ValAttempt<R>,
    ): ValResult<R> = attempt.run()
}

private class ValCounting : ValInterceptor {
    var answered = 0L

    override suspend fun <R> intercept(
        call: CallInfo,
        attempt: ValAttempt<R>,
    ): ValResult<R> {
        val r = attempt.run()
        answered++
        return r
    }
}

// ── the shipped class's interceptors ────────────────────────────────────────────────────────────────────

private object Tail : Interceptor {
    override suspend fun <R> intercept(
        call: CallInfo,
        attempt: Attempt<R>,
    ): CallResult<R> = attempt.run()
}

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

private class Exchange(
    unit: Boolean,
) : CallInfo {
    override var id: CallId = CallId(0)
    override val replay: ReplaySafety get() = ReplaySafety.Safe
    override val resume: Resume get() = Resume.FromStart

    // One terminal per arm: the two run()s have different return types.
    val shipped: Attempt<Any> =
        if (unit) {
            object : Attempt<Any> {
                override suspend fun run(): CallResult<Any> = CallResult.ok(Unit)

                override fun repeat(why: Failure): Repeat = Repeat.Never
            }
        } else {
            object : Attempt<Any> {
                override suspend fun run(): CallResult<Any> = CallResult.ok(ANSWER)

                override fun repeat(why: Failure): Repeat = Repeat.Never
            }
        }

    val value: ValAttempt<Any> =
        if (unit) {
            object : ValAttempt<Any> {
                override suspend fun run(): ValResult<Any> = ValResult.ok(Unit)

                override fun repeat(why: Failure): Repeat = Repeat.Never
            }
        } else {
            object : ValAttempt<Any> {
                override suspend fun run(): ValResult<Any> = ValResult.ok(ANSWER)

                override fun repeat(why: Failure): Repeat = Repeat.Never
            }
        }
}

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class CallLayerCostBenchmarks {
    @Param("class", "value")
    var shape = "class"

    @Param("tail", "work")
    var layerKind = "tail"

    @Param("0", "1", "3", "5")
    var layers = 0

    @Param("string", "unit")
    var answer = "string"

    private lateinit var exchange: Exchange
    private var boundShipped: Attempt<Any>? = null
    private var boundValue: ValAttempt<Any>? = null
    private var sink = 0L

    @Setup
    fun setup() {
        exchange = Exchange(answer == "unit")
        if (shape == "class") {
            val interceptors = List(layers) { if (layerKind == "tail") Tail else Counting() }
            boundShipped =
                if (interceptors.isEmpty()) {
                    Interceptors.None.wrap(exchange, exchange.shipped)
                } else {
                    Interceptors.of(interceptors[0], *interceptors.drop(1).toTypedArray()).wrap(exchange, exchange.shipped)
                }
        } else {
            var inner: ValAttempt<Any> = exchange.value
            for (i in 0 until layers) {
                inner = ValLayer(if (layerKind == "tail") ValTail else ValCounting(), exchange, inner, exchange.value)
            }
            boundValue = inner
        }
    }

    @Benchmark
    @OperationsPerInvocation(CALLS)
    fun calls(): Long {
        sink = 0L
        val s = boundShipped
        val v = boundValue
        suspend {
            if (s != null) {
                for (i in 0 until CALLS) {
                    exchange.id = CallId(i.toLong())
                    sink += s.run().fold({ it.hashCode() and 1 }, { -1 })
                }
            } else {
                for (i in 0 until CALLS) {
                    exchange.id = CallId(i.toLong())
                    sink += v!!.run().fold({ it.hashCode() and 1 }, { -1 })
                }
            }
        }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        return sink
    }
}
