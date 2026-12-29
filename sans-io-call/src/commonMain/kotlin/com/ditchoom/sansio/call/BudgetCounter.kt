package com.ditchoom.sansio.call

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/**
 * The shared count behind a [RetryBudget]: calls and retries in each of [BUCKETS] buckets spanning the window. Exact and
 * lock-free: every decision is one compare-and-set on the current bucket's word against sums of past buckets that no
 * longer change. Time only moves the window forward (a reading behind it counts in the current bucket).
 *
 * Moving to a later bucket (a roll) is done by whichever call first sees the later time, and helped by any other: the
 * roller claims the roll with its own operation ([Window.rollTo]), seals the current word so no count is lost, and the
 * next window is built from the sealed count, the past buckets and the roller's operation, the same by anyone who
 * builds it; the first installed is the one. The roller's operation takes effect when the next window is installed. A
 * roll allocates a window per helper; nothing else does.
 */
internal class BudgetCounter(
    budget: RetryBudget,
    private val pause: Pause = Pause.None,
) {
    private val percent = budget.percent.toLong()
    private val minimum = budget.minimum.toLong()
    private val bucketNanos = (budget.window.inWholeNanoseconds / BUCKETS).coerceAtLeast(1)
    private val head = AtomicReference(Window(0, LongArray(PAST) { NONE }, LongArray(PAST), 0, 0, 0))

    /** A call was made at [now]. */
    fun deposit(now: Long) {
        act(now, DEPOSIT)
    }

    /** A retry at [now]: whether the budget allows it, and if so it is counted. */
    fun withdraw(now: Long): Boolean = act(now, WITHDRAW)

    private fun act(
        now: Long,
        kind: Long,
    ): Boolean {
        val epoch = now.coerceAtLeast(0) / bucketNanos
        while (true) {
            val w = head.load()
            if (w.rollTo.load() != NONE) {
                help(w)
                continue
            }
            if (epoch > w.epoch) {
                if (w.rollTo.compareAndSet(NONE, epoch shl 1 or kind)) {
                    pause.at(Pause.ROLL_CLAIMED)
                    val next = help(w)
                    return kind == DEPOSIT || retries(next.opened) == 1L
                }
                continue
            }
            val v = w.current.load()
            if (v < 0) {
                help(w)
                continue
            }
            val next =
                if (kind == DEPOSIT) {
                    if (calls(v) == FIELD) v else v + CALL
                } else {
                    if (!allows(w.pastCalls + calls(v), w.pastRetries + retries(v)) || retries(v) == FIELD) return false
                    v + 1
                }
            if (w.current.compareAndSet(v, next)) return true
        }
    }

    /** Completes [w]'s claimed roll: seals its count, builds and installs the next window. Answers the window it built, equal to the one installed. */
    private fun help(w: Window): Window {
        var v: Long
        while (true) {
            v = w.current.load()
            if (v < 0 || w.current.compareAndSet(v, v or SEALED)) break
        }
        pause.at(Pause.SEALED)
        // Every helper builds the same window from the same sealed word and claim; the first installed is the one.
        val next = successor(w, v and SEALED.inv(), w.rollTo.load())
        head.compareAndSet(w, next).let { }
        return next
    }

    /** The window at the claimed epoch: [w]'s buckets still inside it, [final] as [w]'s own, and the roller's operation applied. */
    private fun successor(
        w: Window,
        final: Long,
        roll: Long,
    ): Window {
        val epoch = roll shr 1
        val epochs = LongArray(PAST) { NONE }
        val counts = LongArray(PAST)
        var calls = 0L
        var retries = 0L
        var k = 0
        for (i in -1 until PAST) {
            val e = if (i < 0) w.epoch else w.pastEpochs[i]
            val c = if (i < 0) final else w.pastCounts[i]
            if (e == NONE || e <= epoch - BUCKETS) continue
            epochs[k] = e
            counts[k] = c
            calls += calls(c)
            retries += retries(c)
            k++
        }
        val withdraw = roll and 1L == WITHDRAW
        val allowed = !withdraw || allows(calls, retries)
        val current = if (withdraw) (if (allowed) 1L else 0L) else CALL
        return Window(epoch, epochs, counts, calls, retries, current)
    }

    private fun allows(
        calls: Long,
        retries: Long,
    ): Boolean = retries + 1 <= maxOf(minimum, calls * percent / 100)

    private fun calls(v: Long): Long = (v ushr CALL_SHIFT) and FIELD

    private fun retries(v: Long): Long = v and FIELD

    /** One bucket's window: past buckets frozen, the current bucket's count in one word. */
    private class Window(
        val epoch: Long,
        val pastEpochs: LongArray,
        val pastCounts: LongArray,
        val pastCalls: Long,
        val pastRetries: Long,
        /** The current word as built: the roller's own operation, counted or (a refused withdraw) not. */
        val opened: Long,
    ) {
        /** Calls in bits 31–61, retries in 0–30; [SEALED] once a roll has taken it. */
        val current = AtomicLong(opened)

        /** The roll claimed: `epoch shl 1 or operation`; [NONE] until then. */
        val rollTo = AtomicLong(NONE)
    }

    /** Named points where a test runs a racing call, forcing one interleaving. Production's is [None]. */
    fun interface Pause {
        fun at(point: Int)

        companion object {
            /** A roller claimed its roll and has not yet sealed the current word. */
            const val ROLL_CLAIMED = 1

            /** A roll's current word is sealed; the next window is not yet installed. */
            const val SEALED = 2

            val None: Pause = Pause { }
        }
    }

    companion object {
        const val BUCKETS = 10
        private const val PAST = BUCKETS - 1
        private const val NONE = -1L
        private const val DEPOSIT = 0L
        private const val WITHDRAW = 1L
        private const val CALL_SHIFT = 31
        private const val FIELD = (1L shl 31) - 1
        private const val CALL = 1L shl CALL_SHIFT
        private const val SEALED = Long.MIN_VALUE
    }
}
