package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * Which token holds each descriptor number of one native poller. A descriptor closed under the loop leaves the kernel's set by itself, and
 * the process may give its number to another socket the poller then watches. What is still asked of the first one's token must not reach the
 * socket that has the number now, so every change to the kernel's set first asks who [holds] it. The loop thread's.
 */
@LoopOnly
@InternalIoApi
class DescriptorHolders {
    private var tokens = IntArray(INITIAL_DESCRIPTORS) { NOBODY }

    /** [token] holds number [fd] from now on, whoever held it before. */
    fun hold(
        fd: Int,
        token: Int,
    ) {
        if (fd >= tokens.size) {
            var size = tokens.size
            while (size <= fd) size *= 2
            val old = tokens
            tokens = IntArray(size) { if (it < old.size) old[it] else NOBODY }
        }
        tokens[fd] = token
    }

    /** Whether number [fd] is still [token]'s. */
    fun holds(
        fd: Int,
        token: Int,
    ): Boolean = fd in tokens.indices && tokens[fd] == token

    /** [token] lets go of number [fd]; one another token holds by now stays with it. */
    fun release(
        fd: Int,
        token: Int,
    ) {
        if (holds(fd, token)) tokens[fd] = NOBODY
    }

    private companion object {
        const val INITIAL_DESCRIPTORS = 256
        const val NOBODY = -1
    }
}
