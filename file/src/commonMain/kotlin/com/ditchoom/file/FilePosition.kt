package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import kotlin.jvm.JvmInline

/**
 * A place in a file, counted in bytes from its start. Not a [ByteCount]: a size and a place are different things, as an
 * instant is not a duration. A place plus a size is a place, and one place minus another is a size; two places cannot be
 * added, and a place cannot be negative.
 */
@ExperimentalIoApi
@JvmInline
value class FilePosition private constructor(
    /** Bytes before this place. */
    val fromStart: Long,
) : Comparable<FilePosition> {
    /** [count] bytes further on. */
    operator fun plus(count: ByteCount): FilePosition {
        val sum = fromStart + count.inWholeBytes
        if (sum < 0) throw ArithmeticException("a file position past the largest Long: $this plus $count")
        return FilePosition(sum)
    }

    /** [count] bytes back; the start at the earliest. */
    fun backBy(count: ByteCount): FilePosition = FilePosition((fromStart - count.inWholeBytes).coerceAtLeast(0L))

    /** How many bytes lie from [other] to this place, which must not be before it. */
    operator fun minus(other: FilePosition): ByteCount = (fromStart - other.fromStart).bytes

    override fun compareTo(other: FilePosition): Int = fromStart.compareTo(other.fromStart)

    override fun toString(): String = "FilePosition($fromStart)"

    companion object {
        /** The first byte of a file. */
        val Start: FilePosition = FilePosition(0L)

        /** The place [bytes] from the start, or null for a negative count: no file has a place before its start. */
        fun ofOrNull(bytes: Long): FilePosition? = if (bytes < 0) null else FilePosition(bytes)

        /** The place [size] bytes from the start: the end of a file of that size. */
        fun endOf(size: ByteCount): FilePosition = FilePosition(size.inWholeBytes)
    }
}
