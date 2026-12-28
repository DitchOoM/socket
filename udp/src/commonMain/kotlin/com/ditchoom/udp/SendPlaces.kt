@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Where a closed link stands with its connection's cancel. */
private sealed interface Cancel {
    data object NotRequested : Cancel

    /** Closed with sends still awaiting their completion: the last completion cancels the connection, or the drain bound does. */
    data object Draining : Cancel

    data object Cancelled : Cancel
}

/** Whether a completed send must wake the loop: set when a send stopped at the cap, cleared by the wake. */
private sealed interface SendGate {
    data object Flowing : SendGate

    data object Blocked : SendGate
}

/** What a [SendPlaces.drain] found. */
internal enum class Drain {
    /** The link was closed before. */
    Begun,

    /** No send was under way, and the connection was cancelled. */
    Over,

    /** Sends are under way: the last of them cancels the connection, or [SendPlaces.cancelNow] does. */
    Waits,
}

/**
 * The [most] sends a connection holds until each completes: the loop's thread takes a place for each, the platform's threads give it back,
 * and a close waits for the last. [room] runs once for each time the loop was told that there is none and there is again; [cancelled] runs
 * once in all, when a closed link holds no send any more, or when its wait is cut.
 */
internal class SendPlaces(
    private val most: Int,
    private val room: () -> Unit,
    private val cancelled: () -> Unit,
) {
    /** How many sends hold a place, and [CLOSED] once the link is closed: one word, so the last send of a closed link is known as it ends. */
    private val word = AtomicInt(0)
    private val gate = AtomicReference<SendGate>(SendGate.Flowing)
    private val cancel = AtomicReference<Cancel>(Cancel.NotRequested)

    /** The loop: a place for one send. After a false one the loop says so with [full]. */
    fun take(): Boolean = word.incrementAndFetch() and COUNT <= most

    /**
     * The loop, after a [take] that found none, which counted all the same. A completion from now on runs [room]; one that came before the mark
     * found nobody to tell, so it is run here.
     */
    fun full() {
        leave()
        gate.store(SendGate.Blocked)
        if (word.load() and COUNT < most) tellRoom()
    }

    /** The loop: the place it took is not needed. Any thread: a send completed. */
    fun giveBack() {
        leave()
        tellRoom()
    }

    private fun leave() {
        if (word.decrementAndFetch() == CLOSED) cancelNow()
    }

    private fun tellRoom() {
        if (gate.compareAndSet(SendGate.Blocked, SendGate.Flowing)) room()
    }

    /** The link was closed: the connection is cancelled with its last send. */
    fun drain(): Drain {
        if (!cancel.compareAndSet(Cancel.NotRequested, Cancel.Draining)) return Drain.Begun
        if (word.addAndFetch(CLOSED) != CLOSED) return Drain.Waits
        cancelNow()
        return Drain.Over
    }

    /** Any thread: a closed link waits no longer. */
    fun cancelNow() {
        if (cancel.compareAndSet(Cancel.Draining, Cancel.Cancelled)) cancelled()
    }

    /** The connection never became a link: it is cancelled whatever it holds. */
    fun abandon() {
        cancel.store(Cancel.Cancelled)
        cancelled()
    }

    private companion object {
        const val CLOSED = 1 shl 30
        const val COUNT = CLOSED - 1
    }
}

/** Whether the next arrival re-arms the receive: not while the loop has too many to read. */
internal enum class Arming { Armed, Paused }

/**
 * Who arms a connection's next receive, one at a time: its callback while there is room for one more arrival, else the loop, once it read
 * some. The callback wakes the loop after [arrived], so a loop that found nothing to arm looks again.
 */
internal class ReceivePause {
    val arming = AtomicReference(Arming.Armed)

    /** The callback, with its arrival where the loop reads it; it wakes the loop after this. */
    inline fun arrived(
        hasRoom: () -> Boolean,
        arm: () -> Unit,
    ) {
        if (hasRoom()) arm() else arming.store(Arming.Paused)
    }

    /** The loop, after each read. */
    inline fun read(
        hasRoom: () -> Boolean,
        arm: () -> Unit,
    ) {
        if (hasRoom() && arming.compareAndSet(Arming.Paused, Arming.Armed)) arm()
    }
}
