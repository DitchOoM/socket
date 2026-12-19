@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallId
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Resume
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** What an interceptor of [TransportConfig.interceptors] wraps: one dial, one stream open, one session open or one request. */
@InternalSocketApi
enum class OpenKind { Dial, StreamOpen, SessionOpen, Request }

/** What an [OpenCall] opens. */
@InternalSocketApi
sealed interface OpenTarget {
    /** A dial to [dial]. */
    data class Dialing(
        val dial: Dial,
    ) : OpenTarget {
        override fun toString(): String = "dial $dial"
    }

    /** A bind at [at]. */
    data class Binding(
        val at: BindTo,
    ) : OpenTarget {
        override fun toString(): String = "bind $at"
    }

    /** A stream, session or request, in the words a log line shows. */
    data class Named(
        val what: String,
    ) : OpenTarget {
        override fun toString(): String = what
    }
}

/**
 * One dial, stream open, session open or request as the config's interceptors see it ([CallInfo]): made only when the
 * config has an interceptor, so a config with none builds none. [target] is what it opens: a dial's [Dial], a bind's
 * [BindTo], or the words that say what a stream, session or request opens.
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class)
class OpenCall(
    val kind: OpenKind,
    val target: OpenTarget,
    override val replay: ReplaySafety,
) : CallInfo {
    override val id: CallId = CallId(counter.incrementAndFetch())
    override val resume: Resume get() = Resume.FromStart

    override fun toString(): String = "$kind($target, $id)"

    private companion object {
        val counter = AtomicLong(0)
    }
}

/**
 * One open (a dial, a stream open, a session open, a request) that the config's interceptors wrap: the terminal [Attempt] of
 * their chain. [A] is what the open answers (its own result type, which may not be a [com.ditchoom.outcome.Failure]), [V] what
 * an interceptor sees as the value of a call that happened. An interceptor sees a failed open as a [Failure] ([split]), and a
 * failure it answers of its own, or one it took from another attempt, comes back as [A] by [foreign]; the failure of the last
 * attempt comes back as the very answer it was, so what the open said is never reworded.
 */
@InternalSocketApi
abstract class OpenAttempt<A, V> : Attempt<V> {
    private var shown: Failure? = null
    private var native: Any? = null

    /** The open, once, as it answers on its own. */
    protected abstract suspend fun open(): A

    /** [answer] as an interceptor sees it: the value of a call that happened, or the failure that says why not. */
    protected abstract fun split(answer: A): CallResult<V>

    /** The answer for [value], which an interceptor saw as the open's. */
    protected abstract fun join(value: V): A

    /** The answer for a [failure] that no attempt of this open made. */
    protected abstract fun foreign(failure: Failure): A

    final override suspend fun run(): CallResult<V> {
        val answer = open()
        val result = split(answer)
        if (result is CallResult.Failed) {
            shown = result.failure
            native = answer
        }
        return result
    }

    /** This open run through [chain] for [call]: what the chain answers, as [A]. */
    suspend fun through(
        chain: Interceptors,
        call: CallInfo,
    ): A =
        chain.wrap(call, this).run().fold({ join(it) }, { failure ->
            @Suppress("UNCHECKED_CAST")
            if (failure === shown) native as A else foreign(failure)
        })
}

/** An [OpenAttempt] whose answer is an [Outcome]: an interceptor sees the very failure the open made. */
@InternalSocketApi
abstract class OutcomeOpen<V> : OpenAttempt<Outcome<V>, V>() {
    override fun split(answer: Outcome<V>): CallResult<V> = answer.fold({ CallResult.ok(it) }, { CallResult.failed(it) })

    override fun join(value: V): Outcome<V> = Outcome.ok(value)

    override fun foreign(failure: Failure): Outcome<V> = Outcome.failed(failure)
}

/** A dial of any transport as the config's interceptors wrap it: [dial] is one whole dial, and a failed one is repeated as [dialRepeat] says. */
@InternalSocketApi
class DialOpen<V>(
    private val dial: suspend () -> Outcome<V>,
) : OutcomeOpen<V>() {
    override suspend fun open(): Outcome<V> = dial()

    override fun repeat(why: Failure): Repeat = dialRepeat(why)
}

/** Whether a dial that failed with [why] is worth another: it never reached a peer that acted. */
internal fun dialRepeat(why: Failure): Repeat =
    when (why) {
        is Unreachable ->
            when (val failure = why.why) {
                is TransportFailure.Connect.AccessDenied,
                is TransportFailure.Tls.NoApplicationProtocol,
                is TransportFailure.Tls.IdentityUnusable,
                is TlsFault.Platform,
                is TransportFailure.Connect.OutOfMemory,
                is TransportFailure.Connect.DescriptorsExhausted,
                is TransportFailure.Resource,
                -> Repeat.Never
                // A certificate that is not trusted fails the same way on every try.
                else -> if (failure.cause == FailureFacts.Cause.Trust) Repeat.Never else Repeat.Always
            }
        else -> Repeat.Never
    }
