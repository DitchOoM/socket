@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.observe.CallerSide
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.jvm.JvmInline

/** Which operation a [HandedWork] ran for: each [HandedWork.arm] is the next number. */
@JvmInline
internal value class Turn(
    val number: Int,
)

/**
 * Work a stream half's caller hands the connection and takes the answer of, again and again: the caller arms it, the
 * connection answers it once on [hand], the caller takes the answer and arms it for its next operation. At most one
 * operation is on it at a time, because the caller that owns it arms it only after taking the last answer.
 *
 * Whatever reaches the connection later for an earlier operation, such as a cancellation that raced the answer, names
 * that operation's [Turn] and asks [inFlight] first: it finds the work has moved on and does nothing, so it never
 * touches the next operation.
 */
@CallerSide
internal abstract class HandedWork<A : HandAnswer> : ConnWork() {
    /** Answered once per operation; the caller's thread reads it, the connection lands it. */
    internal val hand: Hand<A> = Hand.claimed()

    /** The phase every wait of this work's caller is in, its continuation set before the wait. */
    private var shared: SharedWaitMade<A> = SharedWaitMade.Not

    internal fun waiting(): HandPhase.SharedWait<A> =
        when (val made = shared) {
            is HandPhase.SharedWait -> made
            is SharedWaitMade.Not -> HandPhase.SharedWait<A>(NoCaller).also { shared = it }
        }

    @Volatile
    private var number = 0

    /** The turn of the operation the caller armed last. */
    internal fun turn(): Turn = Turn(number)

    /** A caller that finds this work idle owns it until it takes the answer; one that finds it busy makes its own. */
    internal fun claim(): Owned = hand.claim()

    /** The caller that owns this work: starts the next operation, whose turn is returned. The turn moves before the hand opens. */
    protected fun arm(): Turn {
        number += 1
        hand.open()
        return Turn(number)
    }

    /**
     * Inside the connection: whether the operation of [of] is the one on the hand and has no answer yet. The hand is read
     * first: an open hand is the latest operation's, which only the connection's own answer ends, so while it is open
     * the number read next is that operation's; read the other way round, the caller could arm the next operation
     * between the two reads.
     */
    internal fun inFlight(of: Turn): Boolean = hand.isOpen() && number == of.number

    /** The caller, once it made its result from the answer: the work may be armed again. */
    internal fun answerTaken() {
        when (val made = shared) {
            is HandPhase.SharedWait -> made.forget(NoCaller)
            is SharedWaitMade.Not -> Unit
        }
        hand.taken()
    }
}

/** The continuation of a wait that has not begun. */
private object NoCaller : Continuation<Any?> {
    override val context: CoroutineContext = EmptyCoroutineContext

    override fun resumeWith(result: Result<Any?>) = Unit
}
