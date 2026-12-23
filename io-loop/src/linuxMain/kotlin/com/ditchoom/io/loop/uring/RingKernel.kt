@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import com.ditchoom.io.loop.uring.linux.io_uring_get_events
import com.ditchoom.io.loop.uring.linux.io_uring_register_sync_cancel
import com.ditchoom.io.loop.uring.linux.io_uring_submit
import com.ditchoom.io.loop.uring.linux.io_uring_sync_cancel_reg
import com.ditchoom.io.loop.uring.linux.io_uring_wait_cqe_timeout
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import platform.posix.memset
import platform.posix.usleep

/**
 * What [RingLoop] asks of the kernel and of the clock of its own thread: the calls on its ring and the sleep it takes when the kernel
 * refuses. [RealRingKernel] is the system.
 */
internal interface RingKernel {
    /** `io_uring_submit`: how many entries the kernel took, or `-errno`. */
    fun submit(ring: CPointer<io_uring>): Int

    /** `io_uring_wait_cqe_timeout`: 0 with [completion] set, `-ETIME`, or `-errno`. */
    fun wait(
        ring: CPointer<io_uring>,
        completion: CPointer<CPointerVar<io_uring_cqe>>,
        timeout: CPointer<__kernel_timespec>,
    ): Int

    /** `io_uring_get_events`: has the kernel post the completions it holds back for this ring (deferred task work) without waiting for any. */
    fun reap(ring: CPointer<io_uring>): Int

    /** The loop's own sleep after a refusal: the kernel returned at once, so nothing else paces the loop. */
    fun pause(micros: Int)

    /**
     * `io_uring_register_sync_cancel` (kernel 6.0 on): cancels the operation [userData] with a call of its own, which needs no entry of the
     * submission queue and no `io_uring_enter`, and waits up to [patience] for one that is running. [kernelHoldAfter] reads the answer.
     */
    fun cancelNow(
        ring: CPointer<io_uring>,
        userData: Long,
        patience: KernelWait,
    ): Int
}

internal object RealRingKernel : RingKernel {
    override fun submit(ring: CPointer<io_uring>): Int = io_uring_submit(ring)

    override fun wait(
        ring: CPointer<io_uring>,
        completion: CPointer<CPointerVar<io_uring_cqe>>,
        timeout: CPointer<__kernel_timespec>,
    ): Int = io_uring_wait_cqe_timeout(ring, completion, timeout)

    override fun reap(ring: CPointer<io_uring>): Int = io_uring_get_events(ring)

    override fun pause(micros: Int) {
        usleep(micros.toUInt())
    }

    override fun cancelNow(
        ring: CPointer<io_uring>,
        userData: Long,
        patience: KernelWait,
    ): Int =
        memScoped {
            val asked = alloc<io_uring_sync_cancel_reg>()
            memset(asked.ptr, 0, sizeOf<io_uring_sync_cancel_reg>().convert())
            asked.addr = userData.toULong()
            asked.timeout.tv_sec = patience.seconds
            asked.timeout.tv_nsec = patience.nanosOfSecond
            io_uring_register_sync_cancel(ring, asked.ptr)
        }
}
