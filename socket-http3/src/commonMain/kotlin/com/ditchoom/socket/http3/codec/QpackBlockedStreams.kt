@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.awaitCancellation
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How many streams are blocked on the QPACK encoder stream right now (RFC 9204 §2.1.2), against the
 * `SETTINGS_QPACK_BLOCKED_STREAMS` we advertised. One compare-and-set decides each entry, so two streams racing for the
 * last place cannot both get it and a leaving stream cannot be counted twice: no lock, no window between the test and the
 * count.
 */
internal class QpackBlockedStreams {
    private val blocked = AtomicInt(0)

    /** Streams blocked now. */
    val count: Int get() = blocked.load()

    /** Takes a place if fewer than [limit] are taken; false, taking none, when [limit] streams are blocked already. [afterLoad] runs between reading the count and trying to change it, for a test to interleave there. */
    fun tryEnter(
        limit: Long,
        afterLoad: () -> Unit = {},
    ): Boolean {
        while (true) {
            val now = blocked.load()
            if (now >= limit) return false
            afterLoad()
            if (blocked.compareAndSet(now, now + 1)) return true
        }
    }

    /** Gives back a place [tryEnter] took. */
    fun leave() {
        blocked.addAndFetch(-1)
    }
}

/**
 * The stream a field section arrived on, as far as a section that has to wait for the encoder stream needs it: a way to
 * keep reading what it will need after the wait, and to learn that the stream will never be read again.
 */
internal interface BlockedSection {
    /**
     * A copy of [section] that outlives the borrow it is read from, and the borrow ended, so the stream can be watched
     * while the section waits. Called once, only for a section that waits.
     */
    fun detach(section: ReadBuffer): ReadBuffer

    /**
     * Suspends until the stream is reset by the peer, or the connection ends under it, and returns that failure. Reads
     * nothing the stream holds: what a later read needs is still there when this is cancelled.
     */
    suspend fun awaitAbandoned(): Throwable

    /** A section nothing watches: [detach] keeps [section], and nothing ends the wait but the inserts. */
    object Unwatched : BlockedSection {
        override fun detach(section: ReadBuffer): ReadBuffer = section

        override suspend fun awaitAbandoned(): Throwable = awaitCancellation()
    }
}
