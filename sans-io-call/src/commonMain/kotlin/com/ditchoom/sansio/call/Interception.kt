package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FailureKind
import kotlin.jvm.JvmInline

/**
 * The one interceptor, on client and server alike: it wraps a call and decides whether, when and how often the rest
 * of the chain ([attempt]) runs, and what the call answers. Interceptors are values; [Arounds] chains them.
 *
 * Cost (JVM, `CallAllocationTest`): a call through no interceptor allocates nothing. Each interceptor adds two coroutine
 * frames per call, 88 B without C2's escape analysis, because Kotlin compiles no suspend call returning a value class
 * as a tail call; [Step] is the allocation-free way to edit a head.
 */
@ExperimentalSansIoApi
public interface Around {
    /** Runs the call: `attempt.run()` any number of times, or answers without it. [attempt] is valid until this returns. */
    public suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: Attempt<R, F>,
    ): CallResult<R, F>
}

/** The rest of a call's chain, as one [Around] sees it. Implemented by the protocol binding and by [Arounds]. */
@ExperimentalSansIoApi
public interface Attempt<out R, out F : Any> {
    /** Runs the rest of the chain once. */
    public suspend fun run(): CallResult<R, F>

    /**
     * The protocol's own failure for a refusal generic code decided ([FailureKind.RetryBudgetExhausted], a breaker
     * open): how an [Around] that knows nothing of the protocol answers in its type.
     */
    public fun failure(kind: FailureKind): F
}

/**
 * One call as interceptors see it. One per call, pooled with the protocol's exchange: [id] and [resume] change per
 * call. A route is static and lives on the protocol's own subtype.
 */
@ExperimentalSansIoApi
public interface CallInfo {
    public val id: CallId
    public val replay: ReplaySafety
    public val resume: Resume
}

/** A call's number, unique per client. */
@ExperimentalSansIoApi
@JvmInline
public value class CallId(
    public val raw: Long,
)

/** Whether a call may be sent again without harm when the peer may have acted on it. An open set. */
@ExperimentalSansIoApi
@JvmInline
public value class ReplaySafety private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        if (this ==
            Safe
        ) {
            "ReplaySafety.Safe"
        } else if (this == Unsafe) {
            "ReplaySafety.Unsafe"
        } else {
            "ReplaySafety($id)"
        }

    public companion object {
        /** Repeating it has the effect of doing it once (GET, an idempotent RPC, an MQTT QoS 1 publish's DUP). */
        public val Safe: ReplaySafety = ReplaySafety(0)

        /** Repeating it may act twice: only a call the peer said it did not act on is repeated. */
        public val Unsafe: ReplaySafety = ReplaySafety(1)
    }
}

/** Edits an outgoing head of type [H] (headers, a topic, properties) for a call, with no coroutine and no allocation. */
@ExperimentalSansIoApi
public fun interface Step<in H> {
    public fun apply(
        head: H,
        call: CallInfo,
    )
}

/** Sees an inbound head or message of type [M]; cannot change or drop it (filtering is a `Flow` operator). */
@ExperimentalSansIoApi
public fun interface Tap<in M> {
    public fun see(
        message: M,
        call: CallInfo,
    )
}

/** The server side of the same shape: a generated router ends in one, and [Around] values wrap it. */
@ExperimentalSansIoApi
public fun interface Handler<in Q, out S> {
    public suspend fun handle(request: Q): S
}

/**
 * Interceptors in order, outermost first: a value, shared by every call of a client. [wrap] binds a call's terminal
 * attempt through every layer once (build it with the pooled exchange); each call then runs the bound attempt, at the
 * cost [Around] states per layer.
 */
@ExperimentalSansIoApi
public class Arounds private constructor(
    private val layers: Array<out Around>,
) {
    /** How many interceptors. */
    public val size: Int get() = layers.size

    /** These interceptors, then [inner] closest to the call. */
    public fun then(inner: Around): Arounds = Arounds(arrayOf(*layers, inner))

    /** [attempt] reached through every interceptor for [call]: [attempt] itself when there are none. */
    public fun <R, F : Any> wrap(
        call: CallInfo,
        attempt: Attempt<R, F>,
    ): Attempt<R, F> {
        var inner: Attempt<R, F> = attempt
        for (i in layers.indices.reversed()) inner = Layer(layers[i], call, inner, attempt)
        return inner
    }

    override fun toString(): String = "Arounds(${layers.joinToString()})"

    /** One interceptor's view of the rest of the chain: running it calls the next interceptor in tail position. */
    private class Layer<R, F : Any>(
        private val around: Around,
        private val call: CallInfo,
        private val next: Attempt<R, F>,
        private val terminal: Attempt<R, F>,
    ) : Attempt<R, F> {
        override suspend fun run(): CallResult<R, F> = around.around(call, next)

        override fun failure(kind: FailureKind): F = terminal.failure(kind)
    }

    public companion object {
        /** No interceptor. */
        public val None: Arounds = Arounds(emptyArray())

        /** [first], then each of [more], outermost first. */
        public fun of(
            first: Around,
            vararg more: Around,
        ): Arounds = Arounds(arrayOf(first, *more))
    }
}
