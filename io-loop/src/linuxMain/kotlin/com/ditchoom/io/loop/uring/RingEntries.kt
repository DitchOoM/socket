@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_sqe
import com.ditchoom.io.loop.uring.linux.io_uring_sqe_set_data64
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.memset

/**
 * The entries of [ring]'s submission queue between their preparation and the call that hands them over. The queue counts its entries up
 * without end; the kernel reads one only inside `io_uring_enter`, on the loop's own thread, and moves the head past it. An entry the head has
 * not passed is still the loop's, to be made void. On the loop's thread only.
 */
internal class RingEntries(
    private val ring: CPointer<io_uring>,
) {
    /** The count the next prepared entry gets. */
    val next: UInt get() = ring.pointed.sq.sqe_tail

    /** Whether the kernel has read the entry of [operation]. */
    fun taken(operation: SubmissionRequest): Boolean {
        val head = ring.pointed.sq.khead ?: return true
        return (head.pointed.value - operation.entry).toInt() > 0
    }

    /** Makes the entry of [operation], which is not [taken], one that does nothing and completes as [userData]. */
    fun void(
        operation: SubmissionRequest,
        userData: Long,
    ) {
        val queue = ring.pointed.sq
        val entries = queue.sqes ?: return
        void(entries[(operation.entry and queue.ring_mask).toInt()].ptr, userData)
    }

    /** Whatever a preparation wrote into [sqe] is gone. */
    fun void(
        sqe: CPointer<io_uring_sqe>,
        userData: Long,
    ) {
        memset(sqe, 0, sizeOf<io_uring_sqe>().convert())
        io_uring_prep_nop(sqe)
        io_uring_sqe_set_data64(sqe, userData.toULong())
    }
}
