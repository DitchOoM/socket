@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group
import kotlin.jvm.JvmInline

/**
 * What the memory of one connection tells the observer of its config ([TransportConfig.observe] with [Buffers]): what it took
 * and gave back by size, what is still out when it ends, when its outstanding memory keeps growing, and when a buffer could not
 * be had. A fact is [at] the connection it is about (`tcp#12`, `quic#7`), told by the same name as that connection's other facts.
 * Only memory taken through the config's [TransportConfig.bufferFactory] is seen: code that takes the shared pool directly is not.
 * A buffer's bytes are never in a fact.
 */
sealed interface BufferObserved : Observed

/**
 * The layer of a connection's memory facts, each told at its own level: `Buffers.Problem` a buffer that could not be had,
 * `Buffers.Warning` also a connection that ends with something still out and one whose outstanding memory keeps growing,
 * `Buffers.Info` also each connection's totals at a clean end and each growth of a read or send room, `Buffers.Debug` also each
 * buffer taken and given back. A connection whose config observes none of it pays nothing.
 */
object Buffers : Layer<BufferObserved>("Buffers", { it is BufferObserved })

/**
 * The size class of a buffer: the smallest power of two that holds it, so a buffer of 1 to 64 bytes is class 6 and one of 65 to
 * 128 bytes class 7. Told as its upper bound.
 */
@JvmInline
value class SizeClass internal constructor(
    internal val index: Int,
) {
    /** The largest buffer this class holds. */
    val upTo: ByteCount get() = (1L shl index).bytes

    override fun toString(): String = bounded(1L shl index)

    companion object {
        /** The classes there are: class 40 holds everything from 512 GiB. */
        @InternalSocketApi
        const val COUNT = 41

        /** The class of a buffer of [size] bytes. */
        @InternalSocketApi
        fun of(size: Long): SizeClass =
            when {
                size <= 1L -> SizeClass(0)
                else -> SizeClass(minOf(COUNT - 1, 64 - (size - 1).countLeadingZeroBits()))
            }
    }
}

private fun bounded(size: Long): String =
    when {
        size < 1L shl 10 -> "$size B"
        size < 1L shl 20 -> "${size shr 10} KiB"
        size < 1L shl 30 -> "${size shr 20} MiB"
        else -> "${size shr 30} GiB"
    }

/** How many buffers, of which size classes, and how many bytes in all. */
class BufferCounts internal constructor(
    private val perClass: LongArray,
    /** What they add up to. */
    val bytes: ByteCount,
) {
    /** How many buffers there are. */
    val count: Long = perClass.sum()

    /** Whether there are none. */
    val isEmpty: Boolean get() = count == 0L

    /** How many of [sizeClass]. */
    operator fun get(sizeClass: SizeClass): Long = perClass[sizeClass.index]

    override fun equals(other: Any?): Boolean = other is BufferCounts && other.bytes == bytes && other.perClass.contentEquals(perClass)

    override fun hashCode(): Int = 31 * perClass.contentHashCode() + bytes.hashCode()

    /** `3 buffers (2 of up to 64 B, 1 of up to 4 KiB)`. */
    override fun toString(): String = if (isEmpty) "none" else "$count (${classes()})"

    internal fun classes(): String =
        buildString {
            for (i in perClass.indices) {
                if (perClass[i] == 0L) continue
                if (isNotEmpty()) append(", ")
                append(perClass[i]).append(" up to ").append(SizeClass(i))
            }
        }

    internal fun put(
        out: FactWriter,
        name: String,
    ) = out.group(name, Shown("Buffers")) {
        put("count", count)
        put("bytes", bytes)
        if (!isEmpty) put("classes", Shown(classes()))
    }

    internal companion object {
        val None = BufferCounts(LongArray(SizeClass.COUNT), 0.bytes)
    }
}

/**
 * The connection [at] ended, and its memory came to this: it [took] so much and [gaveBack] so much through its factory, [stillOut]
 * is what it had not given back, and [mostOut] the most it held at once. A [Level.Warning] when anything is still out: the
 * connection ended and keeps buffers, or gives them back late.
 */
@ConsistentCopyVisibility
data class BuffersEnded internal constructor(
    override val at: Where.Link,
    val took: BufferCounts,
    val gaveBack: BufferCounts,
    val stillOut: BufferCounts,
    val mostOut: ByteCount,
) : Fact(),
    BufferObserved {
    override val level: Level get() = if (stillOut.isEmpty) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        took.put(out, "took")
        gaveBack.put(out, "gaveBack")
        stillOut.put(out, "stillOut")
        out.put("mostOut", mostOut)
    }
}

/**
 * The memory the connection [at] holds out reached [out] in [buffers] buffers, and doubled since it was last told (the first time
 * at [BufferSeat.GROWTH_FLOOR]): memory that keeps growing, and whose it is. A [Level.Warning] fact.
 */
@ConsistentCopyVisibility
data class BuffersGrowing internal constructor(
    override val at: Where.Link,
    val out: ByteCount,
    val buffers: Long,
) : Fact(),
    BufferObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("out", this.out)
        out.put("buffers", buffers)
    }
}

/** The connection [at] replaced a buffer of [from] bytes with one of [to]: its read or send room grew. */
@ConsistentCopyVisibility
data class BufferGrew internal constructor(
    override val at: Where.Link,
    val from: ByteCount,
    val to: ByteCount,
) : Fact(),
    BufferObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("from", from)
        out.put("to", to)
    }
}

/** The connection [at] asked its factory for [size] and did not get it, because of [cause]. */
@ConsistentCopyVisibility
data class BufferNotAllocated internal constructor(
    override val at: Where.Link,
    val size: ByteCount,
    val cause: Throwable,
) : Fact(),
    BufferObserved {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) {
        out.put("size", size)
        out.put("cause", cause)
    }
}

/** The connection [at] took a buffer of [size]. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class BufferTaken internal constructor(
    override val at: Where.Link,
    val size: ByteCount,
) : Fact(),
    BufferObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) = out.put("size", size)
}

/** The connection [at] gave back a buffer of [size]. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class BufferGivenBack internal constructor(
    override val at: Where.Link,
    val size: ByteCount,
) : Fact(),
    BufferObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) = out.put("size", size)
}
