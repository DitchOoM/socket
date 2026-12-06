@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.socket.benchmark

import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.call.Around
import com.ditchoom.sansio.call.Arounds
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallId
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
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

// What an Around layer costs per call. "class" is the shipped CallResult (a sealed class: a pass-through layer is a
// tail call); "value" is the @JvmInline value class it replaced, kept here as the baseline (the Val* types: the same
// Around/Attempt/Layer shapes, only the result type differs). "tail" layers end in the rest of the chain; "work"
// layers do something after it. answer=unit answers the shared success of Unit (no holder in the "class" arm).
// Run from the JMH jar with -prof gc; B/op is gc.alloc.rate.norm.

private const val CALLS = 1000
private const val ANSWER = "answer"

// ── the value-class baseline ────────────────────────────────────────────────────────────────────────────

@JvmInline
private value class ValResult<out T, out F : Any>(
    val raw: Any,
) {
    class Failed(
        val failure: Any,
    )

    object NullValue

    inline fun <R> fold(
        ok: (T) -> R,
        failed: (F) -> R,
    ): R =
        if (raw is Failed) {
            @Suppress("UNCHECKED_CAST")
            failed(raw.failure as F)
        } else {
            @Suppress("UNCHECKED_CAST")
            ok((if (raw === NullValue) null else raw) as T)
        }

    companion object {
        fun <T> ok(value: T): ValResult<T, Nothing> = ValResult(value ?: NullValue)
    }
}

private interface ValAround {
    suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: ValAttempt<R, F>,
    ): ValResult<R, F>
}

private interface ValAttempt<out R, out F : Any> {
    suspend fun run(): ValResult<R, F>

    fun failure(kind: FailureKind): F
}

private class ValLayer<R, F : Any>(
    private val around: ValAround,
    private val call: CallInfo,
    private val next: ValAttempt<R, F>,
    private val terminal: ValAttempt<R, F>,
) : ValAttempt<R, F> {
    override suspend fun run(): ValResult<R, F> = around.around(call, next)

    override fun failure(kind: FailureKind): F = terminal.failure(kind)
}

private object ValTail : ValAround {
    override suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: ValAttempt<R, F>,
    ): ValResult<R, F> = attempt.run()
}

private class ValCounting : ValAround {
    var answered = 0L

    override suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: ValAttempt<R, F>,
    ): ValResult<R, F> {
        val r = attempt.run()
        answered++
        return r
    }
}

// ── the shipped class's interceptors ────────────────────────────────────────────────────────────────────

private object Tail : Around {
    override suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: Attempt<R, F>,
    ): CallResult<R, F> = attempt.run()
}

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

private class Exchange(
    unit: Boolean,
) : CallInfo {
    override var id: CallId = CallId(0)
    override val replay: ReplaySafety get() = ReplaySafety.Safe
    override val resume: Resume get() = Resume.FromStart

    // One terminal per arm: the two run()s have different return types.
    val shipped: Attempt<Any, Throwable> =
        if (unit) {
            object : Attempt<Any, Throwable> {
                override suspend fun run(): CallResult<Any, Throwable> = CallResult.ok(Unit)

                override fun failure(kind: FailureKind): Throwable = IllegalStateException(kind.toString())
            }
        } else {
            object : Attempt<Any, Throwable> {
                override suspend fun run(): CallResult<Any, Throwable> = CallResult.ok(ANSWER)

                override fun failure(kind: FailureKind): Throwable = IllegalStateException(kind.toString())
            }
        }

    val value: ValAttempt<Any, Throwable> =
        if (unit) {
            object : ValAttempt<Any, Throwable> {
                override suspend fun run(): ValResult<Any, Throwable> = ValResult.ok(Unit)

                override fun failure(kind: FailureKind): Throwable = IllegalStateException(kind.toString())
            }
        } else {
            object : ValAttempt<Any, Throwable> {
                override suspend fun run(): ValResult<Any, Throwable> = ValResult.ok(ANSWER)

                override fun failure(kind: FailureKind): Throwable = IllegalStateException(kind.toString())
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
    private var boundShipped: Attempt<Any, Throwable>? = null
    private var boundValue: ValAttempt<Any, Throwable>? = null
    private var sink = 0L

    @Setup
    fun setup() {
        exchange = Exchange(answer == "unit")
        if (shape == "class") {
            val arounds = List(layers) { if (layerKind == "tail") Tail else Counting() }
            boundShipped =
                if (arounds.isEmpty()) {
                    Arounds.None.wrap(exchange, exchange.shipped)
                } else {
                    Arounds.of(arounds[0], *arounds.drop(1).toTypedArray()).wrap(exchange, exchange.shipped)
                }
        } else {
            var inner: ValAttempt<Any, Throwable> = exchange.value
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
