@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.testkit

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.close
import platform.posix.dup

/**
 * Runs [block] with the soft descriptor limit set so that [spare] more descriptors can be opened, then puts it back:
 * the next descriptor past them fails with `EMFILE`, whatever the runner's own `ulimit -n`. The limit is the lowest
 * free descriptor number plus [spare], because a new descriptor takes the lowest free number and is refused once that
 * number reaches the soft limit. Returns the limit [block] ran under, and [block]'s result.
 */
suspend fun <T> atDescriptorLimit(
    spare: Int,
    block: suspend (limit: Long) -> T,
): T {
    val lowestFree = dup(0).also { check(it >= 0) { "dup failed" } }
    close(lowestFree)
    val limit = (lowestFree + spare).toLong()
    val saved = softLimit()
    setSoftLimit(limit)
    try {
        return block(limit)
    } finally {
        setSoftLimit(saved)
    }
}

/** `RLIMIT_NOFILE`'s soft limit. Kotlin/Native binds `getrlimit` in `platform.posix` on Apple, `platform.linux` on Linux. */
internal expect fun softLimit(): ULong

private fun setSoftLimit(value: Long) = setSoftLimit(value.toULong())

/** Sets `RLIMIT_NOFILE`'s soft limit to [value], keeping the hard limit. */
internal expect fun setSoftLimit(value: ULong)
