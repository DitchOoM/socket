@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.loop.uring.IoUringFailure
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.SqePreparer
import kotlin.time.Duration
import kotlin.time.TimeSource

// This module's side of the process's io_uring engine (IoUringManager, in :io-loop): the engine reports a ring the kernel refused
// as its own IoUringFailure, and a UDP caller sees the exception this module's API names.

/**
 * Thrown when the io_uring ring cannot be set up: [errno] is the kernel's answer. The usual causes are a
 * container seccomp profile that blocks io_uring (Docker 25+ and Kubernetes `RuntimeDefault`), the
 * `kernel.io_uring_disabled` sysctl, or a kernel older than 5.1. The datagram substrate requires
 * io_uring; there is no epoll fallback in this module.
 */
class IoUringUnavailableException(
    val errno: Int,
) : RuntimeException("") {
    override val message: String get() = "io_uring is unavailable (errno=$errno)"
}

/**
 * [IoUringManager.submitAndWait] with a refused ring answered by [IoUringUnavailableException], the type UDP's callers
 * handle. Inline, so an operation costs no continuation object beyond its caller's (the engine is shared with :tcp, whose callers handle their own).
 */
internal suspend inline fun submitOnRing(
    noinline abandoned: (result: Int) -> Unit = {},
    prepareOp: SqePreparer,
): Int =
    try {
        IoUringManager.submitAndWait(abandoned, prepareOp)
    } catch (e: IoUringFailure) {
        throw IoUringUnavailableException(e.errno)
    }

/** As above, the operation cancelled once [timeout] has passed on [marks]: the clock the caller's configuration holds. */
internal suspend inline fun submitOnRing(
    timeout: Duration,
    marks: TimeSource,
    noinline abandoned: (result: Int) -> Unit = {},
    prepareOp: SqePreparer,
): RingCompletion =
    try {
        IoUringManager.submitAndWait(timeout, marks, abandoned, prepareOp = prepareOp)
    } catch (e: IoUringFailure) {
        throw IoUringUnavailableException(e.errno)
    }
