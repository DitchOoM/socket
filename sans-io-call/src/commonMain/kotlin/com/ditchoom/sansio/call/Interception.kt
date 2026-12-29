@file:MustUseReturnValues

package com.ditchoom.sansio.call

import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.jvm.JvmInline

/**
 * The one interceptor, on client and server alike: it wraps a call and decides whether, when and how often the rest
 * of the chain ([attempt]) runs, and what the call answers. Interceptors are values; [Interceptors] chains them.
 *
 * Cost (JVM, `CallAllocationTest`): a call allocates its one [CallResult]. An interceptor that ends in `attempt.run()`
 * is a tail call and adds nothing; one with work after it adds its own coroutine frame per call. [Step] is the
 * allocation-free way to edit a head.
 */
@ExperimentalSansIoApi
public interface Interceptor {
    /** Runs the call: `attempt.run()` any number of times, or answers without it. [attempt] is valid until this returns. */
    public suspend fun <R> intercept(
        call: CallInfo,
        attempt: Attempt<R>,
    ): CallResult<R>
}

/** The rest of a call's chain, as one [Interceptor] sees it. Implemented by the protocol binding and by [Interceptors]. */
@ExperimentalSansIoApi
public interface Attempt<out R> {
    /** Runs the rest of the chain once. */
    public suspend fun run(): CallResult<R>

    /**
     * Whether a call that failed with [why] may be sent again: what the protocol knows and an [Interceptor] that knows
     * nothing of it does not.
     */
    public fun repeat(why: Failure): Repeat
}

/** Whether a failed call may be sent again. An open set. */
@ExperimentalSansIoApi
@JvmInline
public value class Repeat private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            Never -> "Repeat.Never"
            WhenSafe -> "Repeat.WhenSafe"
            Always -> "Repeat.Always"
            else -> "Repeat($id)"
        }

    public companion object {
        /** The same call fails the same way, or this side ended it. */
        public val Never: Repeat = Repeat(0)

        /** The peer may have acted on it: only a [ReplaySafety.Safe] call. */
        public val WhenSafe: Repeat = Repeat(1)

        /** The peer did not act on it: any call. */
        public val Always: Repeat = Repeat(2)
    }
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

/** The server side of the same shape: a generated router ends in one, and [Interceptor] values wrap it. */
@ExperimentalSansIoApi
public fun interface Handler<in Q, out S> {
    public suspend fun handle(request: Q): S
}

/**
 * Interceptors in order, outermost first: a value, shared by every call of a client. [wrap] binds a call's terminal
 * attempt through every layer once (build it with the pooled exchange); each call then runs the bound attempt, at the
 * cost [Interceptor] states per layer.
 */
@ExperimentalSansIoApi
public class Interceptors private constructor(
    private val layers: Array<out Interceptor>,
) {
    /** How many interceptors. */
    public val size: Int get() = layers.size

    /** These interceptors, then [inner] closest to the call. */
    public fun then(inner: Interceptor): Interceptors = Interceptors(arrayOf(*layers, inner))

    /** [attempt] reached through every interceptor for [call]: [attempt] itself when there are none. */
    public fun <R> wrap(
        call: CallInfo,
        attempt: Attempt<R>,
    ): Attempt<R> {
        var inner: Attempt<R> = attempt
        for (i in layers.indices.reversed()) inner = Layer(layers[i], call, inner, attempt)
        return inner
    }

    override fun toString(): String = "Interceptors(${layers.joinToString()})"

    /** One interceptor's view of the rest of the chain: running it calls the next interceptor in tail position. */
    private class Layer<R>(
        private val interceptor: Interceptor,
        private val call: CallInfo,
        private val next: Attempt<R>,
        private val terminal: Attempt<R>,
    ) : Attempt<R> {
        override suspend fun run(): CallResult<R> = interceptor.intercept(call, next)

        override fun repeat(why: Failure): Repeat = terminal.repeat(why)
    }

    public companion object {
        /** No interceptor. */
        public val None: Interceptors = Interceptors(emptyArray())

        /** [first], then each of [more], outermost first. */
        public fun of(
            first: Interceptor,
            vararg more: Interceptor,
        ): Interceptors = Interceptors(arrayOf(first, *more))
    }
}
