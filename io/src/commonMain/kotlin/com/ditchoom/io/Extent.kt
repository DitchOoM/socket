package com.ditchoom.io

import com.ditchoom.buffer.ByteCount

/**
 * How much of a stream, a file or a copy to take: all that is there ([ToEnd]), or at most a count ([Bytes]). One type for
 * `copy`'s limit, a file's `reader` and `link`, and an in-memory volume's capacity, so no count stands in for "unbounded".
 */
@ExperimentalIoApi
sealed interface Extent {
    /** Everything up to the end. */
    data object ToEnd : Extent {
        override fun toString(): String = "Extent.ToEnd"
    }

    /** At most [count] bytes. */
    class Bytes(
        val count: ByteCount,
    ) : Extent {
        override fun equals(other: Any?): Boolean = other is Bytes && other.count == count

        override fun hashCode(): Int = count.hashCode()

        override fun toString(): String = "Extent.Bytes($count)"
    }
}
