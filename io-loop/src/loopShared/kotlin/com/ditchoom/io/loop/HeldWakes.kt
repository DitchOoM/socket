package com.ditchoom.io.loop

import kotlinx.coroutines.CancellableContinuation

/**
 * The callers a loop wakes while it goes through the channels that are ready, handed on together once it has been through them.
 *
 * A wake is a hand-off to another thread. Made between two reads, it starts a thread that takes its one caller, finds nothing else and
 * goes back to sleep before the loop has read the next channel, so every message pays for a thread's sleep and wake. Handed on
 * together, the callers are a queue that the threads work off without sleeping in between.
 *
 * At most [MOST] are held, and none past a channel that had much to read ([handOn]): the first caller does not wait for the last read of
 * a loop with thousands of channels ready, nor for the copies of a bulk transfer.
 */
@LoopOnly
internal class HeldWakes {
    private enum class Turn { Outside, AtTheReadyChannels }

    private val held = ArrayList<CancellableContinuation<Unit>>(MOST)
    private var turn = Turn.Outside

    /** Wakes [caller] off this thread: now, or as the turn at the ready channels ends. */
    fun wake(caller: CancellableContinuation<Unit>) {
        when (turn) {
            Turn.Outside -> caller.resumeOffThisThread(Result.success(Unit))
            Turn.AtTheReadyChannels -> {
                held.add(caller)
                if (held.size == MOST) handOn()
            }
        }
    }

    /** [reads] is the loop's turn at the ready channels. However it ends, nobody stays held: a caller whose wake is lost waits for ever. */
    inline fun during(reads: () -> Unit) {
        begins()
        try {
            reads()
        } finally {
            ends()
        }
    }

    fun begins() {
        turn = Turn.AtTheReadyChannels
    }

    fun ends() {
        turn = Turn.Outside
        handOn()
    }

    /** Whoever is held is woken now, and whoever is held meanwhile: an executor that runs its work at once runs a woken caller in here. */
    fun handOn() {
        // By index: an iterator would be an object a turn.
        var next = 0
        while (next < held.size) held[next++].resumeOffThisThread(Result.success(Unit))
        held.clear()
    }

    companion object {
        const val MOST = 256
    }
}
