@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * A heap of deadlines owned by one thread, fed lock-free from any. Never blocks and takes the time as an
 * argument: [fireDue] runs, in order of due time and then of arming, every action due at the time it is
 * given.
 *
 * Shared by every timer thread; the thread, the clock and the
 * waiting are the timer's, the queue is the same code. Only `kotlin.concurrent.atomics`, `Int` and `Long` are used
 * outside [StateCell], so it compiles for every target of the module (no pointer-width-dependent type).
 *
 * Arming allocates the [DeadlineNode] and nothing else; disarming allocates nothing. The timer thread's own
 * bookkeeping (the heap's growth) is off that path.
 *
 * [compactMin] is the size from which disarmed nodes are swept out of the heap; a model-checking test
 * lowers it so a scenario of a few nodes reaches the sweep.
 */
@InternalIoApi
class DeadlineQueue(
    private val compactMin: Int = COMPACT_MIN,
    private val lateness: LatenessCell = LatenessCell(),
) {
    /** The inbox: a Treiber stack of nodes, newest first. */
    sealed interface Inbox {
        object End : Inbox
    }

    private val inbox = AtomicReference<Inbox>(Inbox.End)

    /** Nodes disarmed and not yet removed from the queue. */
    private val disarmed = AtomicInt(0)

    /** Nodes made; also the next node's [DeadlineNode.seq]. */
    private val armed = AtomicLong(0L)

    /** Nodes taken out of the queue (fired, or dropped disarmed); written by the timer thread only. */
    private val removed = AtomicLong(0L)

    /** Nodes the timer thread has moved from the inbox into its heap so far. */
    private val drained = AtomicLong(0L)

    /** Nodes made so far, each for one arming; a test counts armings per operation by it. */
    val madeTotal: Long get() = armed.load()

    // Owned by the thread that calls fireDue / nextDue; touched by nothing else.
    private val heap = ArrayList<DeadlineNode>(INITIAL_CAPACITY)

    /**
     * What a drain has taken off the inbox and not yet put in the heap, oldest first. A drain that fails
     * part way (the heap cannot grow) leaves its rest here, and the next drain finishes it, so no node
     * is lost to an error on the timer thread.
     */
    private var draining: Inbox = Inbox.End

    internal fun nextSeq(): Long = armed.fetchAndIncrement()

    internal fun noteDisarmed() {
        disarmed.incrementAndFetch().let { }
    }

    /** Publishes [node], made on this queue; callable from any thread. */
    fun arm(node: DeadlineNode) {
        while (true) {
            val head = inbox.load()
            node.next = head
            if (inbox.compareAndSet(head, node)) return
        }
    }

    /** A deadline for [dueNanos] that runs [action]; not yet armed. */
    fun node(
        dueNanos: Long,
        action: Runnable,
    ): DeadlineNode = RunnableNode(this, dueNanos, action)

    /** Arms a new deadline for [dueNanos] that runs [action]. */
    fun arm(
        dueNanos: Long,
        action: Runnable,
    ): DeadlineNode = node(dueNanos, action).also(::arm)

    /** Nodes held, disarmed ones included; what a sweep keeps bounded. */
    val size: Int get() = (armed.load() - removed.load()).toInt()

    fun hasInbox(): Boolean = inbox.load() !== Inbox.End

    /**
     * Whether disarmed nodes are most of what the queue holds and numerous enough for [compact] to sweep.
     * Disarming is lock-free and leaves its node where it is, so under a busy stream whose bound never
     * expires they would pile up until the thread next looks; whoever arms asks this and wakes it to sweep,
     * which costs one pass per [compactMin] disarmed nodes.
     */
    fun needsSweep(): Boolean {
        val dead = disarmed.load()
        return dead >= compactMin && dead * 2 >= size
    }

    /** Moves what was armed into the heap, oldest first, so equal due times fire in the order they were armed. */
    private fun drain() {
        if (draining === Inbox.End) {
            var chain = inbox.exchange(Inbox.End)
            // The stack is newest-first: reverse it. Allocation-free, so nothing here can fail half way.
            var reversed: Inbox = Inbox.End
            while (chain is DeadlineNode) {
                val following = chain.next
                chain.next = reversed
                reversed = chain
                chain = following
            }
            draining = reversed
        }
        while (true) {
            val cursor =
                when (val rest = draining) {
                    Inbox.End -> break
                    is DeadlineNode -> rest
                }
            val following = cursor.next
            push(cursor)
            drained.incrementAndFetch().let { }
            cursor.next = Inbox.End
            draining = following
        }
        compact()
    }

    /** Runs every live action due at [nowNanos], in order, and drops the disarmed nodes that are due. */
    fun fireDue(nowNanos: Long) {
        drain()
        while (heap.isNotEmpty()) {
            val top = heap[0]
            if (top.dueNanos > nowNanos) return
            pop()
            if (!top.fireIfArmed(lateness, nowNanos)) disarmed.decrementAndFetch().let { }
        }
    }

    /**
     * When the queue next needs looking at, after draining the inbox: the earliest deadline, which may be a disarmed
     * one. The thread sleeps towards it and drops it there, so a bound re-armed on every operation (each later than
     * the disarmed one) finds a thread already asleep and wakes nothing.
     *
     * A disarmed deadline due within [staleHorizonNanos] of [nowNanos] is dropped instead: waking at it costs a pass
     * and saves a wake only for armings later still, and a deadline that short armed and disarmed over and over (the
     * driver's own timers, on Kotlin/Native) would wake the thread every time one fell due.
     */
    fun nextDue(
        nowNanos: Long,
        staleHorizonNanos: Long = STALE_HORIZON_NANOS,
    ): NextDue {
        drain()
        while (heap.isNotEmpty()) {
            val top = heap[0]
            if (top.isDisarmed() && top.dueNanos - nowNanos < staleHorizonNanos) {
                pop()
                disarmed.decrementAndFetch().let { }
                continue
            }
            return NextDue.at(top.dueNanos)
        }
        return NextDue.None
    }

    /** Sweeps disarmed nodes out of the heap when they are most of it, so a burst of cancelled long deadlines is bounded. */
    private fun compact() {
        if (heap.size < compactMin || disarmed.load() * 2 < heap.size) return
        val before = heap.size
        heap.removeAll { it.isDisarmed() }
        val dropped = before - heap.size
        disarmed.addAndFetch(-dropped).let { }
        removed.addAndFetch(dropped.toLong()).let { }
        for (i in heap.size / 2 - 1 downTo 0) siftDown(i)
    }

    private fun before(
        a: DeadlineNode,
        b: DeadlineNode,
    ): Boolean = a.dueNanos < b.dueNanos || (a.dueNanos == b.dueNanos && a.seq < b.seq)

    private fun push(node: DeadlineNode) {
        heap.add(node)
        siftUp(heap.size - 1)
    }

    private fun pop() {
        removed.incrementAndFetch().let { }
        val last = heap.removeAt(heap.size - 1)
        if (heap.isNotEmpty()) {
            heap[0] = last
            siftDown(0)
        }
    }

    private fun siftUp(from: Int) {
        var i = from
        val node = heap[i]
        while (i > 0) {
            val parent = (i - 1) / 2
            if (!before(node, heap[parent])) break
            heap[i] = heap[parent]
            i = parent
        }
        heap[i] = node
    }

    private fun siftDown(from: Int) {
        var i = from
        val node = heap[i]
        while (true) {
            var child = 2 * i + 1
            if (child >= heap.size) break
            if (child + 1 < heap.size && before(heap[child + 1], heap[child])) child++
            if (!before(heap[child], node)) break
            heap[i] = heap[child]
            i = child
        }
        heap[i] = node
    }

    companion object {
        private const val INITIAL_CAPACITY = 64
        const val COMPACT_MIN = 4096

        /** A disarmed deadline nearer than this is dropped, not slept towards ([nextDue]): 100 ms. */
        const val STALE_HORIZON_NANOS = 100_000_000L
    }
}
