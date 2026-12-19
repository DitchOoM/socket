@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A link in a [WorkInbox]: the next item, the end of the chain, or the marker of a shut inbox. */
@InternalIoApi
sealed interface InboxLink<out T> {
    data object End : InboxLink<Nothing>
}

/** What [WorkInbox.push] answers: the inbox took the item, or it was shut and says how its owner ended ([E]). */
@InternalIoApi
sealed interface Pushed<out E> {
    data object Open : Pushed<Nothing>
}

/** The marker of a shut inbox. The submitter of refused work reads the end from the same word it was refused by. */
@InternalIoApi
class Shut<out E>(
    val end: E,
) : InboxLink<Nothing>,
    Pushed<E>

/** An item that can sit in one [WorkInbox] at a time. The item is its own link, so pushing it allocates nothing. */
@Queue
@InternalIoApi
abstract class InboxItem<T : InboxItem<T>> : InboxLink<T> {
    @Link
    internal var next: InboxLink<T> = InboxLink.End

    /** This item as its own type, so the inbox runs it without a cast. */
    abstract fun self(): T

    /** The inbox is about to link this item: whether it may. An item made for one push always may. */
    internal open fun claim(): Boolean = true

    /** The item left the inbox (it is about to run, or the inbox refused it). */
    internal open fun release() = Unit
}

/** Whether a [ReusableInboxItem] sits in an inbox. */
private sealed interface Queued {
    data object Not : Queued

    data object InInbox : Queued
}

/**
 * An item pushed again and again. The inbox links the item itself, so a push while it was queued would link it to itself and
 * cut every item queued after it out of the chain; here the inbox does not push it twice. A push while it is queued is the
 * queued run (the run reads its state when it runs); one made once it started is a run of its own.
 */
@Queue
@InternalIoApi
abstract class ReusableInboxItem<T : InboxItem<T>> : InboxItem<T>() {
    private val queued = AtomicReference<Queued>(Queued.Not)

    final override fun claim(): Boolean = queued.compareAndSet(Queued.Not, Queued.InInbox)

    final override fun release() = queued.store(Queued.Not)
}

/** What a [WorkInbox] does with the items it took once running one of them threw. */
private enum class AfterThrow {
    /** A drain: the items not run yet go back, beneath what was pushed since, for the next drain or the shut. */
    Requeue,

    /** A shut: every item is still told, and a throw goes on after the last. */
    RunTheRest,
}

/** Whether running an item returned. */
private enum class Ran { No, Yes }

/**
 * Many producers, no lock. Producers push onto a stack; a consumer takes the whole stack in one exchange and runs it
 * oldest first. Once shut, a push is refused with the end the inbox was shut with. An item a run threw on is not run
 * again; the items taken with it are never dropped ([AfterThrow]).
 */
@Queue
@InternalIoApi
class WorkInbox<T : InboxItem<T>, E> {
    private val head = AtomicReference<InboxLink<T>>(InboxLink.End)

    /** A reusable item that is queued already is not linked again: the queued run is the answer, [Pushed.Open]. */
    fun push(item: T): Pushed<E> {
        if (!item.claim()) return Pushed.Open
        while (true) {
            val seen = head.load()
            // Only shut() writes a Shut into this inbox, and it writes an E.
            @Suppress("UNCHECKED_CAST")
            if (seen is Shut<*>) {
                item.release()
                return seen as Shut<E>
            }
            item.next = seen
            if (head.compareAndSet(seen, item)) return Pushed.Open
        }
    }

    /**
     * Runs every item pushed before this call, oldest first; returns how many. Several threads may drain at once: each
     * takes the whole chain it saw with one compare-and-set, so the chains they run are disjoint and no item runs twice.
     * When a run throws, the items after it go back ahead of what was pushed since and the throw goes on; into an inbox
     * shut meanwhile, they are run here, as a drain of a shut inbox's items is.
     */
    fun drain(run: (T) -> Unit): Int = runAll(take(InboxLink.End), run, AfterThrow.Requeue)

    /** Consumer only, once. Refuses every later push with [end] and runs what was still queued, oldest first, each whatever another threw. */
    fun shut(
        end: E,
        run: (T) -> Unit,
    ): Int = runAll(take(Shut(end)), run, AfterThrow.RunTheRest)

    private fun take(replacement: InboxLink<T>): InboxLink<T> {
        while (true) {
            val seen = head.load()
            if (seen is Shut<*>) return InboxLink.End
            if (head.compareAndSet(seen, replacement)) return seen
        }
    }

    private fun runAll(
        taken: InboxLink<T>,
        run: (T) -> Unit,
        afterThrow: AfterThrow,
    ): Int = runOldestFirst(reversed(taken), run, afterThrow)

    private fun runOldestFirst(
        chain: InboxLink<T>,
        run: (T) -> Unit,
        afterThrow: AfterThrow,
    ): Int {
        var oldestFirst = chain
        var count = 0
        while (oldestFirst is InboxItem<T>) {
            val item = oldestFirst
            oldestFirst = item.next
            item.next = InboxLink.End
            item.release()
            count++
            var ran = Ran.No
            try {
                run(item.self())
                ran = Ran.Yes
            } finally {
                when (ran) {
                    Ran.Yes -> Unit
                    Ran.No ->
                        when (afterThrow) {
                            AfterThrow.Requeue -> runOldestFirst(requeue(oldestFirst), run, afterThrow)
                            AfterThrow.RunTheRest -> runOldestFirst(oldestFirst, run, afterThrow)
                        }
                }
            }
        }
        return count
    }

    /**
     * Puts [oldestFirst], taken and not run, back beneath every item pushed since, so each producer's order holds;
     * returns what is left to run here: nothing, or, once the inbox was shut, those items and any taken with them.
     */
    private fun requeue(oldestFirst: InboxLink<T>): InboxLink<T> {
        var beneath = reversed(oldestFirst)
        while (beneath is InboxItem<T>) {
            when (val seen = head.load()) {
                is Shut<*> -> return reversed(beneath)
                is InboxItem<T> -> if (head.compareAndSet(seen, InboxLink.End)) beneath = seen.over(beneath)
                InboxLink.End -> if (head.compareAndSet(seen, beneath)) return InboxLink.End
            }
        }
        return InboxLink.End
    }

    fun looksEmpty(): Boolean = head.load() !is InboxItem<T>
}

/** [chain] in the other order, relinked in place. */
private fun <T : InboxItem<T>> reversed(chain: InboxLink<T>): InboxLink<T> {
    var rest = chain
    var done: InboxLink<T> = InboxLink.End
    while (rest is InboxItem<T>) {
        val following = rest.next
        rest.next = done
        done = rest
        rest = following
    }
    return done
}

/** This newest-first chain, taken whole, with [beneath] linked under its oldest item; returns its head. */
private fun <T : InboxItem<T>> InboxItem<T>.over(beneath: InboxLink<T>): InboxItem<T> {
    var last: InboxItem<T> = this
    var next = last.next
    while (next is InboxItem<T>) {
        last = next
        next = last.next
    }
    last.next = beneath
    return this
}
