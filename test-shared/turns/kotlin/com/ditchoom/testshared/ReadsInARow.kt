package com.ditchoom.testshared

import com.ditchoom.io.ByteIn
import com.ditchoom.io.read
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.math.max

/**
 * The most one-byte reads in a row that a reader of [total] bytes makes with no turn for a coroutine beside it, on the caller's dispatcher, which has
 * one thread. All of the bytes have come before the first read, so no read waits for the peer.
 */
internal suspend fun ByteIn.longestRowOfReads(total: Int): Int =
    coroutineScope {
        read(atLeast = total) { readByte() }.fold({ }, { error("not all came: $it") })
        var reads = 0
        var last = 0
        var longest = 0
        val others =
            launch {
                while (true) {
                    last = reads
                    yield()
                }
            }
        repeat(total - 1) {
            read { readByte() }.fold({ }, { error("$it") })
            reads++
            longest = max(longest, reads - last)
        }
        others.cancel()
        longest
    }
