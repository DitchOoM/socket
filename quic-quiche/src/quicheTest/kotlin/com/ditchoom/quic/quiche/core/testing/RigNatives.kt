@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The memory [nativeBytes] made for rigs, for a run that watches it ([watch]: the JVM test run's listener does; nothing is kept
 * otherwise). Nobody frees a rig's memory unless the rig does, no collector knows it, and the JVM counts it against its limit on JDK 21
 * only: what a class leaves is asked of the buffers themselves, so the answer is the same on every JDK.
 */
internal object RigNatives {
    private sealed interface Made {
        /** Nobody watches. */
        data object Unwatched : Made

        data object None : Made

        class One(
            val owner: PlatformBuffer,
            val before: Made,
        ) : Made
    }

    private val made = AtomicReference<Made>(Made.Unwatched)

    /** From here on the memory made is kept in mind, until the next call of [left]. */
    fun watch() = made.store(Made.None)

    fun made(owner: PlatformBuffer) {
        while (true) {
            val before = made.load()
            if (before is Made.Unwatched || made.compareAndSet(before, Made.One(owner, before))) return
        }
    }

    /** What was made since [watch] or the last call and is not freed. */
    fun left(): RigLeft {
        var at = made.exchange(Made.None)
        var buffers = 0
        var bytes = 0L
        while (at is Made.One) {
            val owner = at.owner
            if (owner is CloseableBuffer && !owner.isFreed) {
                buffers++
                bytes += owner.capacity.toLong()
            }
            at = at.before
        }
        return RigLeft(buffers, bytes)
    }
}

/** Native memory of rigs that nobody freed. */
internal data class RigLeft(
    val buffers: Int,
    val bytes: Long,
)
