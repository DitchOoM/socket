@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.jvm.JvmInline

/** A turn was given up that nobody had: whoever gives it up took it before, so this is its own bug. */
internal class NobodysTurnGivenUp : IllegalStateException()

/** What the lane is told of memory that is wanted back. */
internal sealed interface LetGoAsk {
    class Wanted(
        val lent: ReadBuffer,
    ) : LetGoAsk

    class Done(
        val lent: ReadBuffer,
        val number: Int,
    ) : LetGoAsk
}

/** What a turn is about. Who wants both takes [Cuts] first. */
internal enum class Place {
    /** Which segments are the next [Portion]'s, and which are cut already. */
    Cuts,

    /** The memory of the [Portion] under way. */
    Step,
}

/**
 * Who may look at the lent bytes of one writer, and who wants some of them back: one word a connection. As long as nobody gives up on a
 * write it is a constant, so the writer's turns allocate nothing. The first ask, or a wait for a turn, puts a [Met] there, with the turn
 * the writer has in it; with the last of them gone the word is a constant again. Every change is one compare-and-set of the whole.
 *
 * The last to wait for a turn is the next to have it: whoever has one gives it up without waiting for a peer, so nobody waits long.
 */
@JvmInline
internal value class LentTurns private constructor(
    private val word: AtomicReference<State>,
) {
    constructor() : this(AtomicReference<State>(Nobody))

    private sealed interface State {
        val cuts: Turn
        val step: Turn
        val asks: Asks
    }

    private data object Nobody : State {
        override val cuts: Turn get() = Turn.Free
        override val step: Turn get() = Turn.Free
        override val asks: Asks get() = Asks.None
    }

    private data object Cutting : State {
        override val cuts: Turn get() = Turn.Alone
        override val step: Turn get() = Turn.Free
        override val asks: Asks get() = Asks.None
    }

    private data object Stepping : State {
        override val cuts: Turn get() = Turn.Free
        override val step: Turn get() = Turn.Alone
        override val asks: Asks get() = Asks.None
    }

    /** What the constants do not say: somebody asks, waits, or has both turns. */
    private class Met(
        override val cuts: Turn,
        override val step: Turn,
        override val asks: Asks,
    ) : State

    private sealed interface Turn {
        data object Free : Turn

        /** Somebody has it. */
        sealed interface Taken : Turn

        data object Alone : Taken

        /** Somebody has it, and [waiter] waits, above who waited before. */
        class Awaited(
            val waiter: CancellableContinuation<Unit>,
            val below: Taken,
        ) : Taken
    }

    /** The asks not looked at yet, the newest first. */
    private sealed interface Asks {
        data object None : Asks

        class Ask(
            val ask: LetGoAsk,
            val below: Asks,
        ) : Asks
    }

    private fun State.of(place: Place): Turn =
        when (place) {
            Place.Cuts -> cuts
            Place.Step -> step
        }

    private fun State.with(
        place: Place,
        turn: Turn,
    ): State =
        when (place) {
            Place.Cuts -> stateOf(turn, step, asks)
            Place.Step -> stateOf(cuts, turn, asks)
        }

    private fun stateOf(
        cuts: Turn,
        step: Turn,
        asks: Asks,
    ): State =
        when {
            asks !== Asks.None -> Met(cuts, step, asks)
            cuts === Turn.Free && step === Turn.Free -> Nobody
            cuts === Turn.Alone && step === Turn.Free -> Cutting
            cuts === Turn.Free && step === Turn.Alone -> Stepping
            else -> Met(cuts, step, asks)
        }

    /** Nobody has a turn, waits or asks: the word is the constant it began as. */
    val isNobodys: Boolean get() = word.load() === Nobody

    /** Takes the turn when it is free: whether it was. */
    fun tryTake(place: Place): Boolean {
        while (true) {
            val now = word.load()
            if (now.of(place) !== Turn.Free) return false
            if (word.compareAndSet(now, now.with(place, Turn.Alone))) return true
        }
    }

    /**
     * Waits for the turn. A cancelled wait has not got it. The wait is the last thing it does, so a turn that is free costs no object; and it
     * is not inline, as that would keep one more field over the wait in the writer of each idle connection.
     */
    suspend fun take(place: Place): Unit = if (tryTake(place)) Unit else awaitTurn(place)

    private suspend fun awaitTurn(place: Place): Unit = suspendCancellableCoroutine { waiter -> join(place, waiter) }

    private fun join(
        place: Place,
        waiter: CancellableContinuation<Unit>,
    ) {
        while (true) {
            val now = word.load()
            when (val turn = now.of(place)) {
                Turn.Free ->
                    if (word.compareAndSet(now, now.with(place, Turn.Alone))) {
                        handTo(place, waiter)
                        return
                    }
                is Turn.Taken -> if (word.compareAndSet(now, now.with(place, Turn.Awaited(waiter, turn)))) return
            }
        }
    }

    /** Gives the turn on, to who waits for it. */
    fun give(place: Place) {
        while (true) {
            val now = word.load()
            when (val turn = now.of(place)) {
                Turn.Free -> throw NobodysTurnGivenUp()
                Turn.Alone -> if (word.compareAndSet(now, now.with(place, Turn.Free))) return
                is Turn.Awaited ->
                    if (word.compareAndSet(now, now.with(place, turn.below))) {
                        handTo(place, turn.waiter)
                        return
                    }
            }
        }
    }

    /** A waiter that was cancelled does not take it: it goes on to the next. */
    private fun handTo(
        place: Place,
        waiter: CancellableContinuation<Unit>,
    ) = waiter.resume(Unit) { _, _, _ -> give(place) }

    /** Runs [block] in the turn. */
    suspend inline fun <T> holding(
        place: Place,
        block: () -> T,
    ): T {
        take(place)
        try {
            return block()
        } finally {
            give(place)
        }
    }

    /** Any thread. The lane is told after ([DriverLane.LET_GO]), so that it looks again. */
    fun ask(ask: LetGoAsk) {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, stateOf(now.cuts, now.step, Asks.Ask(ask, now.asks)))) return
        }
    }

    /** Takes every ask there is. The lane's. */
    fun eachAsk(look: (LetGoAsk) -> Unit) {
        while (true) {
            val now = word.load()
            var at = now.asks
            if (at === Asks.None) return
            if (!word.compareAndSet(now, stateOf(now.cuts, now.step, Asks.None))) continue
            while (at is Asks.Ask) {
                look(at.ask)
                at = at.below
            }
            return
        }
    }
}
