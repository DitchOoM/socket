@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.reference

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.awaitCancellation
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// Frozen: what com.ditchoom.socket.http3 had at 417f5cb97, for QpackReferenceTests to hold QPACK to.

internal class ReferenceQpackBlockedStreams {
    private val blocked = AtomicInt(0)

    val count: Int get() = blocked.load()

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

    fun leave() {
        blocked.addAndFetch(-1)
    }
}

internal interface ReferenceBlockedSection {
    fun detach(section: ReadBuffer): ReadBuffer

    suspend fun awaitAbandoned(): Throwable

    object Unwatched : ReferenceBlockedSection {
        override fun detach(section: ReadBuffer): ReadBuffer = section

        override suspend fun awaitAbandoned(): Throwable = awaitCancellation()
    }
}
