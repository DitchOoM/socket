package com.ditchoom.outcome

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private const val LENT = 0
private const val RELEASED = 1

/**
 * Bytes a failure keeps for later analysis (an error body, trailers, offending bytes): an OWNED copy, never a lent or
 * pooled buffer. Bounded so a bad peer cannot cause an out-of-memory: [EvidenceBudget] caps each copy, the sum of them
 * per owner, and the sum across the process. Past a cap the copy is cut short and says so: [truncated] and
 * [originalSize]. A success path never makes one.
 *
 * Evidence is LENT: the handling blocks (`orReturn { }`, `getOrElse { }`, the `no` arm of `fold`) return it to its
 * budget when the block ends, and [EvidenceBudget.close] returns what is still out when the owner ends. After either,
 * [get], [decodeToString] and [copy] throw [EvidenceReleased]; [size], [originalSize], [truncated] and [toString] still
 * answer. Take a [copy] inside the block to keep the bytes: it is owned, unbudgeted and stays valid.
 */
@OptIn(ExperimentalAtomicApi::class)
public class Evidence private constructor(
    // The one place this module holds a ByteArray: the owned copy itself. Never exposed; read through get/decodeToString.
    @Suppress("NoByteArrayInProd") // owned evidence copy; the module has no buffer dependency to hold it in
    private val bytes: ByteArray,
    /** How many bytes there were before the cap, as far as it is known. */
    public val originalSize: OriginalSize,
    private val hold: Hold,
) {
    // What a copy is lent from: a budget (until the block ends or the budget closes), or nothing (it stays valid).
    private sealed interface Hold {
        fun live(): Boolean

        fun release(bytes: Int)

        object Unbudgeted : Hold {
            override fun live(): Boolean = true

            override fun release(bytes: Int) = Unit
        }

        class Lent(
            private val budget: EvidenceBudget,
        ) : Hold {
            private val state = AtomicInt(LENT)

            override fun live(): Boolean = state.load() == LENT && !budget.isClosed()

            override fun release(bytes: Int) {
                if (state.compareAndSet(LENT, RELEASED)) budget.giveBack(bytes)
            }
        }
    }

    private val live: Boolean get() = hold.live()

    /** How many bytes were kept. */
    public val size: Int get() = bytes.size

    /** Whether fewer bytes were kept than there were. */
    public val truncated: Boolean get() = originalSize is OriginalSize.AtLeast || originalSize.bytes > bytes.size

    /** The kept byte at [index], `0 until `[size]. */
    public operator fun get(index: Int): Byte {
        ensureLive()
        return bytes[index]
    }

    /** The kept bytes as UTF-8 text; what is not well-formed reads as U+FFFD. */
    public fun decodeToString(): String {
        ensureLive()
        return bytes.decodeToString()
    }

    /**
     * Hands the kept bytes to [sink] as the array that holds them and how many of its leading bytes are the evidence, in one
     * call: for copying them into a buffer whole. The array is this evidence's own: [sink] reads it and neither keeps it nor
     * writes to it. Throws [EvidenceReleased] once released.
     */
    public fun writeTo(sink: EvidenceSink) {
        ensureLive()
        sink.accept(bytes, bytes.size)
    }

    /** An owned copy that holds no budget and stays valid after this one is released. Take it inside the block. */
    public fun copy(): Evidence {
        ensureLive()
        @Suppress("NoByteArrayInProd") // owned evidence copy
        val own = bytes.copyOf()
        return Evidence(own, originalSize, Hold.Unbudgeted)
    }

    /** Gives the bytes back to the budget; once. Called by the handling blocks. */
    @PublishedApi
    internal fun release() {
        hold.release(bytes.size)
    }

    private fun ensureLive() {
        if (!live) throw EvidenceReleased(bytes.size)
    }

    /**
     * Two evidences are equal when they kept the same bytes of the same original size: what a test of an application compares
     * with. One that is released holds nothing to compare and is equal only to itself. Never reads a released copy.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Evidence || !live || !other.live) return false
        return originalSize == other.originalSize && bytes.contentEquals(other.bytes)
    }

    // Stable for the life of the copy, released or not: the size and the original size only.
    override fun hashCode(): Int = size * 31 + originalSize.hashCode()

    override fun toString(): String =
        when {
            !live -> "<$size bytes, released>"
            truncated -> "Evidence(size=$size, originalSize=$originalSize, truncated)"
            else -> "Evidence(size=$size)"
        }

    /** Fills an [Evidence] byte by byte; made by [EvidenceBudget.capture]. */
    public class Fill
        @PublishedApi
        internal constructor(
            granted: Int,
            private val originalSize: OriginalSize,
            private val owner: EvidenceBudget,
        ) {
            @Suppress("NoByteArrayInProd") // owned evidence copy
            private val bytes = ByteArray(granted)

            @PublishedApi
            internal fun set(
                index: Int,
                value: Byte,
            ) {
                bytes[index] = value
            }

            @PublishedApi
            internal fun granted(): Int = bytes.size

            @PublishedApi
            internal fun done(): Evidence = Evidence(bytes, originalSize, if (bytes.isEmpty()) Hold.Unbudgeted else Hold.Lent(owner))
        }

    public companion object {
        /** No bytes, and none dropped. */
        @Suppress("NoByteArrayInProd") // the empty owned copy
        public val None: Evidence = Evidence(ByteArray(0), OriginalSize.Exactly(0), Hold.Unbudgeted)
    }
}

/** How many bytes a failure had before [Evidence] kept some: counted, or known only from below because the reading stopped or was cut. */
public sealed interface OriginalSize {
    /** The number that is known: all of them, or the least there were. */
    public val bytes: Long

    /** There were [bytes]. */
    public class Exactly(
        override val bytes: Long,
    ) : OriginalSize {
        override fun equals(other: Any?): Boolean = other is Exactly && other.bytes == bytes

        override fun hashCode(): Int = bytes.hashCode()

        override fun toString(): String = "$bytes"
    }

    /** There were [bytes] at least, and how many more nobody knows. */
    public class AtLeast(
        override val bytes: Long,
    ) : OriginalSize {
        override fun equals(other: Any?): Boolean = other is AtLeast && other.bytes == bytes

        override fun hashCode(): Int = bytes.hashCode().inv()

        override fun toString(): String = "at least $bytes"
    }
}

/** Takes the bytes of an [Evidence] in one piece: [Evidence.writeTo]. */
public fun interface EvidenceSink {
    /** The evidence's first [length] bytes are in [bytes]; read them here and keep neither the array nor a view of it. */
    @Suppress("NoByteArrayInProd") // the evidence is held as an array; this hands it over for one bulk copy into a buffer
    public fun accept(
        bytes: ByteArray,
        length: Int,
    )
}

/**
 * How much evidence one failure may keep and how much a whole budget (a connection) may. Final; start from [Default].
 * `with...` makes a changed copy.
 */
public class EvidenceLimits private constructor(
    public val perFailureBytes: Int,
    public val totalBytes: Long,
) {
    public fun withPerFailureBytes(bytes: Int): EvidenceLimits = EvidenceLimits(nonNegative(bytes.toLong()).toInt(), totalBytes)

    public fun withTotalBytes(bytes: Long): EvidenceLimits = EvidenceLimits(perFailureBytes, nonNegative(bytes))

    override fun toString(): String = "EvidenceLimits(perFailureBytes=$perFailureBytes, totalBytes=$totalBytes)"

    public companion object {
        /** 1 KiB a failure, 256 KiB a budget. */
        public val Default: EvidenceLimits = EvidenceLimits(1_024, 256L * 1_024)

        private fun nonNegative(bytes: Long): Long {
            if (bytes < 0) throw EvidenceLimitOutOfRange(bytes)
            return bytes
        }
    }
}

/** An [EvidenceLimits] `with...` was given [asked], which is negative. */
public class EvidenceLimitOutOfRange(
    public val asked: Long,
) : IllegalArgumentException()

/** [Evidence] was used after it was released; it holds [size] bytes you can no longer read. Take `copy()` in the block. */
public class EvidenceReleased internal constructor(
    public val size: Int,
) : IllegalStateException() {
    override val message: String get() = releasedMessage(size)
}

private fun releasedMessage(size: Int): String =
    "Evidence of $size bytes was used after it was released: it is lent to the handling block " +
        "(orReturn, getOrElse, fold) and its owner's close(). Call copy() on it inside the block to keep the bytes."

/**
 * Where evidence is taken from: one per owner (a connection), so a long-lived connection cannot run another's budget
 * dry, under a process-wide ceiling of [PROCESS_CEILING_BYTES] across every budget. Lock-free; safe from any thread.
 * The handling blocks hand each failure's bytes back as they end; [close] hands back everything still out when the
 * owner ends, and evidence still out after that reads as released.
 */
@OptIn(ExperimentalAtomicApi::class)
public class EvidenceBudget(
    public val limits: EvidenceLimits = EvidenceLimits.Default,
) {
    private val left = AtomicLong(limits.totalBytes)
    private val closed = AtomicBoolean(false)

    /** Bytes still available to later failures of this owner. */
    public fun remaining(): Long = left.load()

    /**
     * Copies up to `min(originalSize, available, perFailureBytes, remaining)` bytes, reading byte `i` from [byteAt]
     * (`0 until available`). The result owns them until the handling block ends or [close]; where fewer were kept than
     * [originalSize], it says so. [originalSize] is how many bytes the failure had, [available] how many [byteAt] can
     * read of them.
     */
    public inline fun capture(
        originalSize: Long,
        available: Int,
        byteAt: (Int) -> Byte,
    ): Evidence = if (originalSize <= 0) Evidence.None else capture(OriginalSize.Exactly(originalSize), available, byteAt)

    /** As the other [capture], for a failure whose bytes were not all counted: [OriginalSize.AtLeast]. */
    public inline fun capture(
        originalSize: OriginalSize,
        available: Int,
        byteAt: (Int) -> Byte,
    ): Evidence {
        val fill = Evidence.Fill(reserve(minOf(originalSize.bytes, available.toLong())), originalSize, this)
        for (i in 0 until fill.granted()) fill.set(i, byteAt(i))
        return fill.done()
    }

    /** The owner ended: returns everything still held, to this budget and to the process; later captures keep nothing. */
    public fun close() {
        if (!closed.compareAndSet(false, true)) return
        val back = limits.totalBytes - left.exchange(limits.totalBytes)
        returnToProcess(back)
    }

    internal fun isClosed(): Boolean = closed.load()

    internal fun giveBack(bytes: Int) {
        if (closed.load()) return
        val back = bytes.toLong()
        while (true) {
            val now = left.load()
            if (left.compareAndSet(now, minOf(limits.totalBytes, now + back))) break
        }
        returnToProcess(back)
    }

    @PublishedApi
    internal fun reserve(want: Long): Int {
        if (closed.load()) return 0
        val ask = minOf(want, limits.perFailureBytes.toLong())
        val own = takeFrom(left, ask)
        if (own <= 0) return 0
        val granted = takeFrom(process, own)
        if (granted < own) giveBackOwn(own - granted)
        if (closed.load()) {
            returnToProcess(granted)
            return 0
        }
        return granted.toInt()
    }

    private fun giveBackOwn(bytes: Long) {
        while (true) {
            val now = left.load()
            if (left.compareAndSet(now, minOf(limits.totalBytes, now + bytes))) return
        }
    }

    private fun takeFrom(
        pool: AtomicLong,
        ask: Long,
    ): Long {
        while (true) {
            val now = pool.load()
            val take = minOf(ask, now)
            if (take <= 0) return 0
            if (pool.compareAndSet(now, now - take)) return take
        }
    }

    public companion object {
        /** The most evidence every budget in the process may hold together: 64 MiB. */
        public const val PROCESS_CEILING_BYTES: Long = 64L * 1_024 * 1_024

        private val process = AtomicLong(PROCESS_CEILING_BYTES)

        private fun returnToProcess(bytes: Long) {
            if (bytes <= 0) return
            while (true) {
                val now = process.load()
                if (process.compareAndSet(now, minOf(PROCESS_CEILING_BYTES, now + bytes))) return
            }
        }
    }
}

/** A failure that keeps [evidence]: lent to the block that handles it and returned when the block ends. */
public interface Evidenced {
    /** What was kept, or [Evidence.None]. */
    public val evidence: Evidence
}

/** Returns what a failure kept to its budget; called by the handling blocks when they end. */
@PublishedApi
internal fun Failure.releaseEvidence() {
    if (this is Evidenced) evidence.release()
}
