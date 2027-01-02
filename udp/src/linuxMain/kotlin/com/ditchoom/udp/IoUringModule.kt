@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.uring.IoUringFailure
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.SqePreparer
import com.ditchoom.transport.IoUringUnavailableException

// This module's side of the process's io_uring engine (IoUringManager, in :io-loop): the engine reports a ring the kernel refused
// as its own IoUringFailure, and a UDP caller sees the same exception a TCP caller does, `com.ditchoom.transport.IoUringUnavailableException`.

/**
 * [IoUringManager.submitAndWait] with a refused ring answered by [IoUringUnavailableException], the one type both TCP's and UDP's callers
 * handle. Inline, so an operation costs no continuation object beyond its caller's (the engine is shared with :tcp).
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
