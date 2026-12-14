@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.IoUringFailure
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.SqePreparer
import com.ditchoom.transport.IoUringUnavailableException
import kotlin.time.Duration
import kotlin.time.TimeSource

// This module's side of the process's io_uring engine (IoUringManager, in :io-loop): the engine reports a ring the kernel refused
// as its own IoUringFailure, and a TCP caller sees the exception this module's API names.

/**
 * [IoUringManager.submitAndWait] with a refused ring answered by [IoUringUnavailableException], the type TCP's callers
 * handle. Inline, so an operation costs no continuation object beyond its caller's (the engine is shared with :udp,
 * whose callers handle their own).
 */
internal suspend inline fun submitOnRing(
    noinline abandoned: (result: Int) -> Unit = {},
    prepareOp: SqePreparer,
): Int =
    try {
        IoUringManager.submitAndWait(abandoned, prepareOp)
    } catch (e: IoUringFailure) {
        throw IoUringUnavailableException(e.errno, e.message ?: "io_uring is unavailable (errno=${e.errno})")
    }

/** As above, the operation cancelled once [timeout] has passed on [marks]: the clock the caller's configuration holds. */
internal suspend inline fun submitOnRing(
    timeout: Duration,
    marks: TimeSource,
    noinline abandoned: (result: Int) -> Unit = {},
    noinline onCompleted: ((result: Int) -> Unit)? = null,
    prepareOp: SqePreparer,
): Int =
    try {
        IoUringManager.submitAndWait(timeout, marks, abandoned, onCompleted, prepareOp)
    } catch (e: IoUringFailure) {
        throw IoUringUnavailableException(e.errno, e.message ?: "io_uring is unavailable (errno=${e.errno})")
    }
