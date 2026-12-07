@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.RLIMIT_NOFILE
import platform.posix.close
import platform.posix.dup
import platform.posix.getrlimit
import platform.posix.rlimit
import platform.posix.setrlimit

/**
 * Runs [block] with the soft descriptor limit set so that [spare] more descriptors can be opened, then puts it back:
 * the next descriptor past them fails with `EMFILE`, whatever the runner's own `ulimit -n`. The limit is the lowest
 * free descriptor number plus [spare], because a new descriptor takes the lowest free number and is refused once that
 * number reaches the soft limit. Returns the limit [block] ran under, and [block]'s result.
 */
internal suspend fun <T> atDescriptorLimit(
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

private fun softLimit(): ULong =
    memScoped {
        val now = alloc<rlimit>()
        check(getrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "getrlimit failed" }
        now.rlim_cur.convert()
    }

private fun setSoftLimit(value: Long) = setSoftLimit(value.toULong())

private fun setSoftLimit(value: ULong) {
    memScoped {
        val now = alloc<rlimit>()
        check(getrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "getrlimit failed" }
        now.rlim_cur = value.convert()
        check(setrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "setrlimit($value) failed" }
    }
}
