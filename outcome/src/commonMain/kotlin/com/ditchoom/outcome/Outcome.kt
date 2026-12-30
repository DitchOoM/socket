@file:MustUseReturnValues
@file:OptIn(ExperimentalContracts::class)

package com.ditchoom.outcome

import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.jvm.JvmInline

/**
 * What one call came to: its value [R], or the [Failure] that says why not. No outcome of the network is an exception.
 *
 * ```kotlin given="client: ByteIn, parse: (com.ditchoom.io.Lent) -> String"
 * val user = client.read { parse(this) }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * A call that returns a value without waiting allocates nothing for it: the outcome IS the value, or the failure leaf.
 * Success of `Unit` is [Ok].
 */
@JvmInline
public value class Outcome<out R>
    @PublishedApi
    internal constructor(
        @PublishedApi internal val held: Any?,
    ) {
        /**
         * [ok] of the value, or [no] of why there is none. The failure's evidence is lent to [no] and returned when it ends:
         * read it inside, `copy()` it to keep it.
         */
        public inline fun <T> fold(
            ok: (R) -> T,
            no: (Failure) -> T,
        ): T {
            contract {
                callsInPlace(ok, InvocationKind.AT_MOST_ONCE)
                callsInPlace(no, InvocationKind.AT_MOST_ONCE)
            }
            return when (val now = held) {
                is Kept -> {
                    @Suppress("UNCHECKED_CAST")
                    ok(now.value as R)
                }
                is Failure ->
                    try {
                        no(now)
                    } finally {
                        now.releaseEvidence() // lent to the block: back to its budget when the block ends
                    }
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    ok(now as R)
                }
            }
        }

        override fun toString(): String =
            when (val now = held) {
                is Kept -> "Outcome.Ok(${now.value})"
                is Failure -> now.toString() // printing is not handling: the evidence stays lent to its owner
                else -> "Outcome.Ok($now)"
            }

        /** A success whose value is itself a [Failure], kept apart from the reason a call failed. */
        @PublishedApi
        internal class Kept(
            @PublishedApi internal val value: Any?,
        )

        public companion object {
            /** A call that made [value]. */
            public fun <R> ok(value: R): Outcome<R> = Outcome(if (value is Failure) Kept(value) else value)

            /** A call that did not, for [why]. */
            public fun failed(why: Failure): Outcome<Nothing> = Outcome(why)

            /** The success of a call with nothing to return. */
            public val Ok: Outcome<Unit> = Outcome(Unit)
        }
    }

/** The value, or what [onFailure] makes of why there is none; [onFailure] may leave instead. */
@Suppress("WRONG_INVOCATION_KIND") // the compiler does not read fold's own contract here
public inline fun <R, T : R> Outcome<T>.getOrElse(onFailure: (Failure) -> R): R {
    contract { callsInPlace(onFailure, InvocationKind.AT_MOST_ONCE) }
    return fold({ it }, onFailure)
}

/** The value, or [onFailure] runs and must leave (`return`, `throw`, `continue`). */
@Suppress("WRONG_INVOCATION_KIND") // the compiler does not read fold's own contract here
public inline fun <R> Outcome<R>.orReturn(onFailure: (Failure) -> Nothing): R {
    contract { callsInPlace(onFailure, InvocationKind.AT_MOST_ONCE) }
    return fold({ it }, onFailure)
}
