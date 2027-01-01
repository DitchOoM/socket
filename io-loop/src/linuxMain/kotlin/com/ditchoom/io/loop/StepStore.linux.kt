@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.loop.uring.linux.ring_rec_begin
import com.ditchoom.io.loop.uring.linux.ring_rec_copy
import com.ditchoom.io.loop.uring.linux.ring_rec_number_after
import com.ditchoom.io.loop.uring.linux.ring_rec_thread
import com.ditchoom.io.loop.uring.linux.ring_rec_write
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.set
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

/**
 * Native memory and the C of `UringRing.def`: on x64 an atomic store of Kotlin/Native is a locked instruction, and these are plain ones.
 * The memory goes when nobody has the store any more, so no reader ever finds it freed.
 */
internal actual class StepStore actual constructor(
    entries: Int,
) {
    private val words: CPointer<LongVar> = nativeHeap.allocArray<LongVar>(entries * STEP_WORDS)

    /** Each entry's address, made once: a pointer is an object in Kotlin/Native, and one made for each step would be an allocation on the loop's path. */
    private val at: Array<CPointer<LongVar>> = Array(entries) { (words + it.toLong() * STEP_WORDS)!! }

    @Suppress("unused") // what frees the memory, once the store is gone
    private val freed = createCleaner(words) { nativeHeap.free(it) }

    init {
        for (index in 0 until entries * STEP_WORDS) words[index] = 0L
    }

    actual fun begin(entry: Int) = ring_rec_begin(at[entry])

    actual fun write(
        entry: Int,
        number: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
    ) = ring_rec_write(at[entry], number, a, b, c, d)

    actual fun copy(
        entry: Int,
        out: LongArray,
    ): Long =
        memScoped {
            val words = allocArray<LongVar>(STEP_WORDS - 1)
            val number = ring_rec_copy(at[entry], words)
            // per-byte: not a buffer; the four words of one entry
            for (i in 0 until STEP_WORDS - 1) out[i] = words[i]
            number
        }

    actual fun numberAfter(entry: Int): Long = ring_rec_number_after(at[entry])
}

/** The number `/proc/self/task` and gdb show. */
internal actual fun currentThreadNumber(): Long = ring_rec_thread()
