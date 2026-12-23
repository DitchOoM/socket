package com.ditchoom.quic.quiche.core.stream

import kotlin.jvm.JvmInline

/**
 * How many bytes a stream's next read is given: it starts at [Max], halves while reads use a quarter or less of it and
 * doubles again while they use all, so a reader that takes small steps is given small pieces.
 */
@JvmInline
internal value class ReadChunk private constructor(
    val bytes: Int,
) {
    /** The chunk for the read after one that [asked] for that many bytes and got [read] of them. */
    fun after(
        asked: Int,
        read: Int,
    ): ReadChunk =
        when {
            read >= asked -> ReadChunk(minOf(asked * 2, MAX_BYTES))
            read * SHRINK_BELOW <= asked -> ReadChunk(maxOf(asked / 2, LEAST_BYTES))
            else -> this
        }

    companion object {
        private const val LEAST_BYTES = 2_048
        const val MAX_BYTES = 65_536
        private const val SHRINK_BELOW = 4

        val Max = ReadChunk(MAX_BYTES)
    }
}
