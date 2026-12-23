package com.ditchoom.file

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Counts the calls that use a descriptor, so that it is closed when none of them does: closed under a call, its number may already be
 * another file's. The closing goes to exactly one party, the closer or the last call to [leave].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Uses {
    // Calls under way, with the high bit set once closing.
    private val state = AtomicInt(0)

    /** Whether the descriptor may be used, until [leave]: false once it is closing, and then nothing is to be left. */
    fun enter(): Boolean {
        while (true) {
            val s = state.load()
            if (s < 0) return false
            if (state.compareAndSet(s, s + 1)) return true
        }
    }

    /** Whether the closing is now the caller's to do. */
    fun leave(): Boolean {
        while (true) {
            val s = state.load()
            if (state.compareAndSet(s, s - 1)) return s - 1 == CLOSING
        }
    }

    enum class Close {
        /** Nobody uses it: the closing is the caller's to do. */
        Now,

        /** Calls are under way, and the last of them is told to close it. */
        WithTheLast,

        /** Somebody closed it before. */
        Already,
    }

    fun close(): Close {
        while (true) {
            val s = state.load()
            if (s < 0) return Close.Already
            if (state.compareAndSet(s, s or CLOSING)) return if (s == 0) Close.Now else Close.WithTheLast
        }
    }

    private companion object {
        const val CLOSING = Int.MIN_VALUE
    }
}
