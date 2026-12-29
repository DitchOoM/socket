@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.client

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Renewal
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Which lending of an exchange's content is under way, and how many are inside it: one word, moved only by compare-and-set. Numbers only go up,
 * so whoever kept the number of an earlier lending gets into no later one, however late it comes. They do not begin again either: an exchange
 * whose numbers [areSpent] is given up, and the next call has a new one.
 */
internal class Lendings(
    first: Int = 0,
) {
    private val word = AtomicLong(first.toLong() shl NUMBER)

    /** The lending under way, or the next one. */
    val now: Int get() = numberOf(word.load())

    /** The last number there is has come: nothing is lent under it. */
    val areSpent: Boolean get() = now == LAST

    fun isOpen(number: Int): Boolean = now == number

    /** Gets inside lending [number]; false when it is over. Whoever is inside [exit]s, and soon: it never suspends there. */
    fun enter(number: Int): Boolean {
        while (true) {
            val w = word.load()
            if (numberOf(w) != number) return false
            if (word.compareAndSet(w, w + 1)) return true
        }
    }

    /**
     * One that comes after [over] is not waited for by anybody: what a read has of a pool's memory it has with the content's turn, which the
     * leaving call looks at, and what it copies of the head it has counted in [HeadKept.Octets]. The rest of a call is garbage-collected.
     */
    fun exit(number: Int) {
        while (true) {
            val w = word.load()
            // The lending ended meanwhile, and counts nobody any more.
            if (numberOf(w) != number || word.compareAndSet(w, w - 1)) return
        }
    }

    /** The lending under way is over: nobody gets inside it any more. [Renewal.InUse] when somebody is, whose its content then stays. */
    @OptIn(InternalIoApi::class)
    fun over(): Renewal {
        while (true) {
            val w = word.load()
            if (word.compareAndSet(w, (numberOf(w) + 1).toLong() shl NUMBER)) return if (w.toInt() == 0) Renewal.Renewed else Renewal.InUse
        }
    }

    private fun numberOf(w: Long): Int = (w ushr NUMBER).toInt()

    private companion object {
        const val NUMBER = 32

        /** The number before the first. */
        const val LAST = -1
    }
}
