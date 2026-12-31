@file:OptIn(ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.passes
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
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** What an interceptor of [TransportConfig.interceptors] wraps: one dial, one stream open, one session open or one request. */
@InternalSocketApi
enum class OpenKind { Dial, StreamOpen, SessionOpen, Request }

/** What an [OpenCall] opens. */
@InternalSocketApi
sealed interface OpenTarget {
    /** A dial to [dial]. */
    @Value
    class Dialing
        @InternalSocketApi
        constructor(
            val dial: Dial,
        ) : OpenTarget {
            override fun toString(): String = "dial $dial"
        }

    /** A bind at [at]. */
    @Value
    class Binding
        @InternalSocketApi
        constructor(
            val at: BindTo,
        ) : OpenTarget {
            override fun toString(): String = "bind $at"
        }

    /** A stream, session or request, in the words a log line shows. */
    @Value
    class Named
        @InternalSocketApi
        constructor(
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
 *
 * An interceptor runs after an open that succeeded too: it may wait, answer a failure, or open again. What the attempts opened and
 * [through] does not answer goes to [release] in [closing], each on its own: nobody waits for the answer's sake, and one that throws takes
 * neither the answer nor another's release with it (it is told to the observer, [ScopeReleaseThrew]). So does what an attempt opens after the
 * answer. [closing] is the owner of these: the client's, which ends them within its own close's bound.
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class)
abstract class OpenAttempt<A, V>(
    private val closing: Releases,
) : Attempt<V> {
    private var shown: Failure? = null
    private var native: Any? = null

    /**
     * What the attempts opened and nobody was answered yet: [NoneOpen], the only value itself, [Several] of them, or [Answered] for good. The
     * value itself, because one is what nearly every open makes. Interceptors may run attempts beside each other.
     */
    private val opened = AtomicReference<Any>(NoneOpen)

    private object NoneOpen

    private object Answered

    private class Several(
        val value: Any,
        val before: Any,
    )

    /** The open, once, as it answers on its own. */
    protected abstract suspend fun open(): A

    /** [answer] as an interceptor sees it: the value of a call that happened, or the failure that says why not. */
    protected abstract fun split(answer: A): CallResult<V>

    /** The answer for [value], which an interceptor saw as the open's. */
    protected abstract fun join(value: V): A

    /** The answer for a [failure] that no attempt of this open made. */
    protected abstract fun foreign(failure: Failure): A

    /** Gives back [value], which this open made and nobody was answered. An interceptor may have done so before: a second time is nothing. */
    protected abstract suspend fun release(value: V)

    final override suspend fun run(): CallResult<V> {
        val answer = open()
        val result = split(answer)
        when (result) {
            is CallResult.Failed -> {
                shown = result.failure
                native = answer
            }
            else -> result.fold({ keep(it) }, { })
        }
        return result
    }

    private fun keep(value: V) {
        // A block's value may be null, and then holds nothing.
        if (value == null) return
        while (true) {
            val before = opened.load()
            if (before === Answered) return giveBack(value)
            if (opened.compareAndSet(before, if (before === NoneOpen) value else Several(value, before))) return
        }
    }

    /** This open run through [chain] for [call]: what the chain answers, as [A]. */
    suspend fun through(
        chain: Interceptors,
        call: CallInfo,
    ): A = answerOf(chain.wrap(call, this))

    private suspend fun answerOf(wrapped: Attempt<V>): A {
        val result =
            try {
                wrapped.run()
            } catch (thrown: Throwable) {
                giveBackAllBut(NoneOpen)
                throw thrown
            }
        return result.fold({ value ->
            giveBackAllBut(value ?: NoneOpen)
            join(value)
        }, { failure ->
            giveBackAllBut(NoneOpen)
            @Suppress("UNCHECKED_CAST")
            if (failure === shown) native as A else foreign(failure)
        })
    }

    @Suppress("UNCHECKED_CAST") // Only [V]s are ever stored beside the three marks.
    private fun giveBackAllBut(answer: Any) {
        var left = opened.exchange(Answered)
        while (left is Several) {
            if (left.value !== answer) giveBack(left.value as V)
            left = left.before
        }
        if (left !== NoneOpen && left !== answer) giveBack(left as V)
    }

    private fun giveBack(value: V) {
        closing.give { release(value) }
    }
}

/**
 * A dial of any transport as the config's interceptors wrap it: `open` is one whole dial, a failed one is repeated as [dialRepeat] says, and
 * `release` closes. An interceptor sees the very failure the dial made. An object with what it dials with, not a class of blocks: a block
 * that suspends costs 80 B each time it runs.
 */
@InternalSocketApi
abstract class DialOpen<V>(
    closing: Releases,
) : OpenAttempt<Outcome<V, NotOpened>, V>(closing) {
    final override fun split(answer: Outcome<V, NotOpened>): CallResult<V> = answer.fold({ CallResult.ok(it) }, { CallResult.failed(it) })

    final override fun join(value: V): Outcome<V, NotOpened> = Outcome.ok(value)

    /** An interceptor ended the dial with a failure of its own: the app's code stopped the open, so it is [Intercepted] (a [NotOpened] it passed on is that). */
    final override fun foreign(failure: Failure): Outcome<V, NotOpened> =
        Outcome.failed(if (failure is NotOpened) failure else Intercepted(failure))

    final override fun repeat(why: Failure): Repeat = dialRepeat(why)
}

/** Whether a dial that failed with [why] is worth another: it never reached a peer that acted. */
@OptIn(InternalOutcomeApi::class)
internal fun dialRepeat(why: Failure): Repeat =
    when (why) {
        // What the app's code, the owner or the options decided, or what the system forbids or has none left of, is the same on every try.
        is Untrusted,
        is NoCommonProtocol,
        is ScopeEnded,
        is OwnCodeThrew,
        is Intercepted,
        is OptionRefused,
        is NotOpened.TurnedAway.EarlyDataRefused,
        is NotOpened.NotAllowed.SystemForbids,
        is NotOpened.NothingLeft.OutOfMemory,
        is NotOpened.NothingLeft.DescriptorsExhausted,
        is NotOpened.NothingLeft.NoSocket,
        -> Repeat.Never
        // A setup that failed for good stays failed; one that waits on threads held by checks that end is tried again. What an alert of the peer
        // says fails the same way on every try (the one table, TlsAlert.kindIn) is not tried again.
        is NotOpened.BadSetup.TlsSetup ->
            when (why.fault) {
                is TransportFailure.Tls.IdentityUnusable, is TlsFault.ServerNameNotTaken -> Repeat.Never
                is TlsFault.SetupFailed -> if (why.kind.passes) Repeat.Always else Repeat.Never
                else -> byKind(why)
            }
        is NotOpened.NotSecure.HandshakeFailed -> if (why.fault is TlsFault.Platform) Repeat.Never else byKind(why)
        is NotOpened.TurnedAway.RefusedByPeer, is NotOpened.NotSecure.OwnCertificateRefused ->
            if (why.kind.passes) Repeat.Always else Repeat.Never
        is NotOpened -> byKind(why)
        else -> Repeat.Never
    }

// A certificate that is not trusted fails the same way on every try.
@OptIn(InternalOutcomeApi::class)
private fun byKind(why: Failure): Repeat = if (why.kind is FailureKind.NotSecure) Repeat.Never else Repeat.Always
