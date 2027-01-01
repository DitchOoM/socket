package com.ditchoom.io.loop

import java.util.concurrent.atomic.AtomicLongArray

/** Ordered stores (`lazySet`): a plain store on x86 and a store-release on arm64, with no fence after them. */
internal actual class StepStore actual constructor(
    entries: Int,
) {
    private val words = AtomicLongArray(entries * STEP_WORDS)

    actual fun begin(entry: Int) = words.lazySet(entry * STEP_WORDS, BEING_WRITTEN)

    actual fun write(
        entry: Int,
        number: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
    ) {
        val at = entry * STEP_WORDS
        words.lazySet(at, BEING_WRITTEN)
        words.lazySet(at + 1, a)
        words.lazySet(at + 2, b)
        words.lazySet(at + 3, c)
        words.lazySet(at + 4, d)
        words.lazySet(at, number)
    }

    actual fun copy(
        entry: Int,
        out: LongArray,
    ): Long {
        val at = entry * STEP_WORDS
        val number = words.get(at)
        // per-byte: not a buffer; the four words of one entry
        for (i in 1 until STEP_WORDS) out[i - 1] = words.get(at + i)
        return number
    }

    actual fun numberAfter(entry: Int): Long = words.get(entry * STEP_WORDS)
}

/** The number a thread dump shows. `threadId()` is JDK 19's name for it. */
@Suppress("DEPRECATION")
internal actual fun currentThreadNumber(): Long = Thread.currentThread().id
