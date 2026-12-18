package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPort
import kotlinx.coroutines.CompletableDeferred

/** How a loop turn mark ended. */
sealed interface Turn {
    /** The loop ran the marker: everything it had queued before the call ran before it. */
    data object Ran : Turn

    /** The loop stopped before it ran the marker; a test that needed the turn failed to get it. */
    data object LoopGone : Turn
}

/** What a marker work item tells: the loop ran it ([ran]), or the loop ended instead ([gone]). Each at most once. */
class TurnSignal internal constructor(
    private val done: CompletableDeferred<Turn>,
) {
    fun ran() {
        done.complete(Turn.Ran)
    }

    fun gone() {
        done.complete(Turn.LoopGone)
    }
}

/** A marker handed to a loop: [await] returns when the loop ran it, or the loop ended. */
class TurnMark internal constructor(
    internal val done: CompletableDeferred<Turn>,
) {
    /** Whether the loop has ran the marker (or ended) yet. */
    val reached: Boolean get() = done.isCompleted

    suspend fun await(): Turn = done.await()
}

/**
 * Hands the loop of this port a marker work item and answers when it was handed. [marker] builds the loop's own kind of work
 * from the [TurnSignal] (a loop's work type is its own): `run` calls [TurnSignal.ran], `gone` calls [TurnSignal.gone].
 *
 * The loop runs work in order and one thread runs it all, so when the marker runs, every item queued before this call has
 * run: a test that replaces "wait until a counter reads N" with this waits for the loop's turn, not for a number, and never
 * for a time. Pair it with a read the loop's own thread publishes after the work (a count, a queue) and the read is settled.
 */
fun <W : InboxItem<W>, E> LoopPort<W, E>.markTurn(marker: (TurnSignal) -> W): TurnMark {
    val done = CompletableDeferred<Turn>()
    submit(marker(TurnSignal(done)))
    return TurnMark(done)
}

/** [markTurn], then waits for the loop to run the marker. */
suspend fun <W : InboxItem<W>, E> LoopPort<W, E>.awaitLoopTurn(marker: (TurnSignal) -> W): Turn = markTurn(marker).await()
