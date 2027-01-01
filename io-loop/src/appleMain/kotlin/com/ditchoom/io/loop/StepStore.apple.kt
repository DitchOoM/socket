@file:OptIn(ExperimentalStdlibApi::class, ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.posix.pthread_threadid_np
import kotlin.concurrent.AtomicLongArray

/** Every Apple target of this module is arm64, where an atomic store is the one instruction an ordered store is. */
internal actual class StepStore actual constructor(
    entries: Int,
) {
    private val words = AtomicLongArray(entries * STEP_WORDS)

    actual fun begin(entry: Int) {
        words[entry * STEP_WORDS] = BEING_WRITTEN
    }

    actual fun write(
        entry: Int,
        number: Long,
        a: Long,
        b: Long,
        c: Long,
        d: Long,
    ) {
        val at = entry * STEP_WORDS
        words[at] = BEING_WRITTEN
        words[at + 1] = a
        words[at + 2] = b
        words[at + 3] = c
        words[at + 4] = d
        words[at] = number
    }

    actual fun copy(
        entry: Int,
        out: LongArray,
    ): Long {
        val at = entry * STEP_WORDS
        val number = words[at]
        // per-byte: not a buffer; the four words of one entry
        for (i in 1 until STEP_WORDS) out[i - 1] = words[at + i]
        return number
    }

    actual fun numberAfter(entry: Int): Long = words[entry * STEP_WORDS]
}

/** The number `sample` and the crash reports show. */
internal actual fun currentThreadNumber(): Long =
    memScoped {
        val number = alloc<ULongVar>()
        pthread_threadid_np(null, number.ptr)
        number.value.toLong()
    }
