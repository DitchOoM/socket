@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.observe.CallerSide
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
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

/** How often work is run: once, or again and again by the stream half that keeps it. */
internal enum class Reuse { Once, Again }

/**
 * What work counts and shares across its operations. Work run once has nothing to count: it makes none of this.
 */
internal sealed interface Turns<out A : HandAnswer> {
    /** Run once: one operation, which the caller that made it takes the answer of and never arms again. */
    data object Single : Turns<Nothing>

    /** Run again and again: it counts its operations and keeps the phase every wait of its caller is in. */
    @CallerSide
    class Counting<A : HandAnswer> : Turns<A> {
        @Volatile
        private var number = 0

        private var shared: SharedWaitMade<A> = SharedWaitMade.Not

        /** The number of the operation armed last. */
        fun current(): Int = number

        /** The next operation's number. */
        fun next(): Int {
            number += 1
            return number
        }

        /** The phase every wait of this work's caller is in, its continuation set before the wait. */
        fun waiting(): HandPhase.SharedWait<A> =
            when (val made = shared) {
                is HandPhase.SharedWait -> made
                is SharedWaitMade.Not -> HandPhase.SharedWait<A>(NoCaller).also { shared = it }
            }

        /** The wait is over and its caller took the answer: the phase holds no coroutine. */
        fun forgotten() {
            when (val made = shared) {
                is HandPhase.SharedWait -> made.forget(NoCaller)
                is SharedWaitMade.Not -> Unit
            }
        }
    }
}

/**
 * Work a stream half's caller hands the connection and takes the answer of: the caller arms it, the connection answers
 * it once on [hand], the caller takes the answer. Work run [Reuse.Again] is armed again for the next operation, and at
 * most one operation is on it at a time, because the caller that owns it arms it only after taking the last answer.
 *
 * Whatever reaches the connection later for an earlier operation, such as a cancellation that raced the answer, names
 * that operation's [Turn] and asks [inFlight] first: it finds the work has moved on and does nothing, so it never
 * touches the next operation.
 */
@CallerSide
internal abstract class HandedWork<A : HandAnswer>(
    reuse: Reuse,
) : ConnWork() {
    /** Answered once per operation; the caller's thread reads it, the connection lands it. */
    internal val hand: Hand<A> = Hand.claimed()

    private val turns = if (reuse == Reuse.Again) Turns.Counting<A>() else Turns.Single

    /** The caller waits for its answer: it is resumed when one lands, or gets it at once. */
    internal fun park(caller: Continuation<A>): Any =
        when (val kept = turns) {
            is Turns.Single -> hand.take(caller)
            is Turns.Counting -> hand.take(caller, kept.waiting())
        }

    /** The cancelling thread: the connection takes back the operation of [of], whose caller's job was cancelled. */
    internal abstract fun withdrawn(of: Turn)

    /**
     * The watch of [context]'s job while the caller waits: when it is cancelled, the operation waited for is withdrawn.
     * Work run once is watched by a handle that holds no turn.
     */
    @OptIn(InternalCoroutinesApi::class)
    internal fun watching(context: CoroutineContext): DisposableHandle {
        val job = context[Job] ?: return NonDisposableHandle
        return when (val kept = turns) {
            is Turns.Single -> job.invokeOnCompletion(onCancelling = true) { _ -> withdrawn(Turn(0)) }
            is Turns.Counting -> {
                val armed = Turn(kept.current())
                job.invokeOnCompletion(onCancelling = true) { _ -> withdrawn(armed) }
            }
        }
    }

    /** The turn of the operation the caller armed last. */
    internal fun turn(): Turn =
        when (val kept = turns) {
            is Turns.Single -> Turn(0)
            is Turns.Counting -> Turn(kept.current())
        }

    /** A caller that finds work run again idle owns it until it takes the answer; one that finds it busy, or work run once, makes its own. */
    internal fun claim(): Owned =
        when (turns) {
            is Turns.Single -> Owned.Busy
            is Turns.Counting -> hand.claim()
        }

    /** The caller that owns this work: starts the next operation, whose turn is returned. The turn moves before the hand opens. */
    protected fun arm(): Turn =
        when (val kept = turns) {
            is Turns.Single -> {
                hand.open()
                Turn(0)
            }
            is Turns.Counting -> {
                val next = Turn(kept.next())
                hand.open()
                next
            }
        }

    /**
     * Inside the connection: whether the operation of [of] is the one on the hand and has no answer yet. The hand is read
     * first: an open hand is the latest operation's, which only the connection's own answer ends, so while it is open
     * the number read next is that operation's; read the other way round, the caller could arm the next operation
     * between the two reads.
     */
    internal fun inFlight(of: Turn): Boolean =
        hand.isOpen() &&
            when (val kept = turns) {
                is Turns.Single -> true
                is Turns.Counting -> kept.current() == of.number
            }

    /** The caller, once it made its result from the answer: work run again may be armed again. */
    internal fun answerTaken() {
        when (val kept = turns) {
            is Turns.Single -> Unit
            is Turns.Counting -> kept.forgotten()
        }
        hand.taken()
    }
}

/**
 * What a stream half keeps of the work its operations run on: its first two operations each run on work made for that
 * operation alone, which is as cheap as work run once; the work of its third is kept, and every later operation runs on
 * it while it is idle. A half that ran once or twice, as most streams do, pays nothing for being able to run again.
 */
internal sealed interface OpSlot<out W : HandedWork<*>> {
    /** No operation has run. */
    data object Fresh : OpSlot<Nothing>

    /** One operation ran on work made for it alone, which is gone. */
    data object FirstGone : OpSlot<Nothing>

    /** Two operations ran on work made for each alone, which is gone. */
    data object SecondGone : OpSlot<Nothing>

    /** The work every operation after the second runs on when it finds it idle. */
    class Kept<W : HandedWork<*>>(
        val work: W,
    ) : OpSlot<W>
}

/**
 * The stream half's work for the caller of its next operation, which owns it until it takes the answer: each of the first
 * two operations gets work made for it alone; the third makes the work the half keeps and runs on; a caller that finds the
 * kept work out gets work made for it alone. Nothing here locks: callers that race to promote make work each and the
 * last one stored is kept, and every caller owns the work it got, because kept work is given only to the caller that
 * claims its hand.
 */
@CallerSide
internal abstract class OpHolder<A : HandAnswer, W : HandedWork<A>> {
    @Volatile
    private var slot: OpSlot<W> = OpSlot.Fresh

    /** What this half keeps now. */
    internal fun kept(): OpSlot<W> = slot

    /** The work for the caller of the next operation, which [made] makes with the [Reuse] it is to run with. */
    internal inline fun idleWork(made: (Reuse) -> W): W =
        when (val seen = slot) {
            is OpSlot.Fresh -> {
                slot = OpSlot.FirstGone
                made(Reuse.Once)
            }
            is OpSlot.FirstGone -> {
                slot = OpSlot.SecondGone
                made(Reuse.Once)
            }
            is OpSlot.SecondGone -> {
                val work = made(Reuse.Again)
                slot = OpSlot.Kept(work)
                work
            }
            is OpSlot.Kept -> if (seen.work.claim() == Owned.Got) seen.work else made(Reuse.Once)
        }
}

/** The continuation of a wait that has not begun. */
private object NoCaller : Continuation<Any?> {
    override val context: CoroutineContext = EmptyCoroutineContext

    override fun resumeWith(result: Result<Any?>) = Unit
}
