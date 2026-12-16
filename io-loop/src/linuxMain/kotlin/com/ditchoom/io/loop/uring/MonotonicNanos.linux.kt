@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.timespec

/** The loop thread's own reading cell, so a stamp per turn allocates nothing. Only the loop thread calls [loopStamp]. */
private val loopCell = nativeHeap.alloc<timespec>()

/** CLOCK_MONOTONIC in nanoseconds, for the loop thread's per-turn stamp (see [IoUringManager.lastWaitReturnedNanos]). */
internal fun loopStamp(): Long {
    clock_gettime(CLOCK_MONOTONIC, loopCell.ptr)
    return loopCell.tv_sec * 1_000_000_000L + loopCell.tv_nsec
}

/** CLOCK_MONOTONIC in nanoseconds, from any thread: the age of a stamp in a failure report. */
internal fun monotonicNanosNow(): Long =
    memScoped {
        val cell = alloc<timespec>()
        clock_gettime(CLOCK_MONOTONIC, cell.ptr)
        cell.tv_sec * 1_000_000_000L + cell.tv_nsec
    }
