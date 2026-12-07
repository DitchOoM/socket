package com.ditchoom.outcome

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Bytes a failure keeps for later analysis (an error body, trailers, offending bytes): an OWNED copy, never a lent or
 * pooled buffer, so it is safe to keep and to log. Bounded so a bad peer cannot cause an out-of-memory: [EvidenceBudget]
 * caps each copy and the sum of them. Past a cap the copy is cut short and says so: [truncated] and [originalSize].
 * A success path never makes one.
 */
public class Evidence private constructor(
    // The one place this module holds a ByteArray: the owned copy itself. Never exposed; read through get/decodeToString.
    @Suppress("NoByteArrayInProd") // owned evidence copy; the module has no buffer dependency to hold it in
    private val bytes: ByteArray,
    /** How many bytes there were before the cap. */
    public val originalSize: Long,
) {
    /** How many bytes were kept. */
    public val size: Int get() = bytes.size

    /** Whether fewer bytes were kept than there were. */
    public val truncated: Boolean get() = originalSize > bytes.size

    /** The kept byte at [index], `0 until `[size]. */
    public operator fun get(index: Int): Byte = bytes[index]

    /** The kept bytes as UTF-8 text; what is not well-formed reads as U+FFFD. */
    public fun decodeToString(): String = bytes.decodeToString()

    override fun toString(): String =
        if (truncated) "Evidence(size=$size, originalSize=$originalSize, truncated)" else "Evidence(size=$size)"

    /** Fills an [Evidence] byte by byte; made by [EvidenceBudget.capture]. */
    public class Fill
        @PublishedApi
        internal constructor(
            granted: Int,
            private val originalSize: Long,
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
            internal fun done(): Evidence = Evidence(bytes, originalSize)
        }

    public companion object {
        /** No bytes, and none dropped. */
        @Suppress("NoByteArrayInProd") // the empty owned copy
        public val None: Evidence = Evidence(ByteArray(0), 0)
    }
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

/**
 * The global (per-connection) evidence budget: every failure's copy is taken from it, so many failures cannot add up
 * past [EvidenceLimits.totalBytes]. Lock-free; safe from any thread.
 */
@OptIn(ExperimentalAtomicApi::class)
public class EvidenceBudget(
    public val limits: EvidenceLimits = EvidenceLimits.Default,
) {
    private val left = AtomicLong(limits.totalBytes)

    /** Bytes still available to later failures. */
    public fun remaining(): Long = left.load()

    /**
     * Copies up to `min(originalSize, available, perFailureBytes, remaining)` bytes, reading byte `i` from [byteAt]
     * (`0 until available`). The result owns them; where fewer were kept than [originalSize], it says so.
     * [originalSize] is how many bytes the failure had, [available] how many [byteAt] can read of them.
     */
    public inline fun capture(
        originalSize: Long,
        available: Int,
        byteAt: (Int) -> Byte,
    ): Evidence {
        if (originalSize <= 0) return Evidence.None
        val fill = Evidence.Fill(reserve(minOf(originalSize, available.toLong())), originalSize)
        for (i in 0 until fill.granted()) fill.set(i, byteAt(i))
        return fill.done()
    }

    /** Hands [evidence]'s bytes back, once it is dropped, so a long-lived connection does not run its budget dry. */
    public fun release(evidence: Evidence) {
        val back = evidence.size.toLong()
        while (true) {
            val now = left.load()
            val next = minOf(limits.totalBytes, now + back)
            if (left.compareAndSet(now, next)) return
        }
    }

    @PublishedApi
    internal fun reserve(want: Long): Int {
        val ask = minOf(want, limits.perFailureBytes.toLong())
        while (true) {
            val now = left.load()
            val take = minOf(ask, now)
            if (take <= 0) return 0
            if (left.compareAndSet(now, now - take)) return take.toInt()
        }
    }
}
