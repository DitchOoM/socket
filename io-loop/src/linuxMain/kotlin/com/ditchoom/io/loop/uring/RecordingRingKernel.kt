@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.readMonotonicWithoutAllocating
import com.ditchoom.io.loop.uring.linux.__kernel_timespec
import com.ditchoom.io.loop.uring.linux.io_uring
import com.ditchoom.io.loop.uring.linux.io_uring_cqe
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.posix.timespec

/** The clock of the ring's loop as its recorder's steps carry it: read twice a turn, and nothing is made for a reading. */
internal class RingClock {
    private val reading = nativeHeap.alloc<timespec>()
    private val at: CPointer<timespec> = reading.ptr

    fun now(): Nanos = Nanos(readMonotonicWithoutAllocating(at, reading))

    fun free() = nativeHeap.free(reading)
}

/** The recorder between the loop and its kernel: what the loop asks of the kernel is written down, and the kernel's answer with it. */
internal class RecordingRingKernel(
    private val kernel: RingKernel,
    private val recorder: LoopRecorder,
) : RingKernel {
    override fun submit(ring: CPointer<io_uring>): Int = kernel.submit(ring).also { recorder.submitted(it) }

    /** The loop writes the wait down itself, where it holds the time it asks for: reading it back from the kernel's structure would make an object. */
    override fun wait(
        ring: CPointer<io_uring>,
        completion: CPointer<CPointerVar<io_uring_cqe>>,
        timeout: CPointer<__kernel_timespec>,
    ): Int = kernel.wait(ring, completion, timeout)

    override fun reap(ring: CPointer<io_uring>): Int = kernel.reap(ring).also { recorder.reaped(it) }

    override fun pause(micros: Int) {
        recorder.paused(micros)
        kernel.pause(micros)
    }

    override fun cancelNow(
        ring: CPointer<io_uring>,
        userData: Long,
        patience: KernelWait,
    ): Int {
        recorder.cancelBegan(userData)
        return kernel.cancelNow(ring, userData, patience).also { recorder.cancelEnded(userData, it) }
    }
}
