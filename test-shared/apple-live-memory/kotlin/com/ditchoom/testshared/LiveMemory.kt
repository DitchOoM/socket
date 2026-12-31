@file:OptIn(BetaInteropApi::class, ExperimentalForeignApi::class, NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.testshared

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import platform.posix.RTLD_DEFAULT
import platform.posix.dlsym
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/**
 * What is alive in this process: blocks of `malloc`, and Kotlin objects. The collector's own count sees only the second. An Objective-C
 * object, a block, and the holder Kotlin/Native makes around a Kotlin object it hands to Objective-C are blocks of `malloc`, so a call
 * that leaves one behind on each turn shows here and in no count of Kotlin objects.
 */
internal class LiveMemory private constructor(
    val blocks: Long,
    val blockBytes: Long,
    val objects: Long,
) {
    companion object {
        /**
         * Once nothing more goes: Network.framework's and the dispatch queues' threads let go of an operation's last blocks a moment after they
         * answered it, so it is read again until a reading finds no fewer than the one before.
         */
        fun settled(): LiveMemory {
            var last = now()
            repeat(MOST_READINGS) {
                val next = now()
                if (next.blocks >= last.blocks && next.objects >= last.objects) return next
                last = next
            }
            return last
        }

        /** After a full collection, whose finalizers have run. */
        private fun now(): LiveMemory {
            GC.collect()
            GC.collect()
            val info = checkNotNull(GC.lastGCInfo) { "the collector told nothing of its run" }
            return memScoped {
                // malloc_statistics_t: an unsigned count of blocks, then three sizes, the first of them the bytes in use.
                val statistics = allocArray<LongVar>(4)
                mallocZoneStatistics(null, statistics)
                LiveMemory(
                    blocks = statistics.reinterpret<UIntVar>()[0].toLong(),
                    blockBytes = statistics[1],
                    objects = info.sweepStatistics.values.sumOf { it.keptCount },
                )
            }
        }

        private const val MOST_READINGS = 200

        /** Not in Kotlin's platform libraries. No zone: the sum over all of them. */
        private val mallocZoneStatistics: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>> =
            checkNotNull(dlsym(RTLD_DEFAULT, "malloc_zone_statistics")) { "no malloc_zone_statistics" }.reinterpret()
    }
}

/** What [operations] more of one kind left alive. */
internal class Growth private constructor(
    private val operations: Int,
    private val blocks: Long,
    private val blockBytes: Long,
    private val objects: Long,
) : Comparable<Growth> {
    constructor(operations: Int, from: LiveMemory, to: LiveMemory) :
        this(operations, to.blocks - from.blocks, to.blockBytes - from.blockBytes, to.objects - from.objects)

    /**
     * What an operation leaves behind is at least one block or one object each time; fewer than one in [ONE_IN] is the process's own.
     *
     * A kept block is a block and its bytes, and a block is at least [MIN_BLOCK_BYTES] of them. So the count of blocks is believed only as far as
     * the bytes carry it. On some simulator runtimes (the tvOS 27.3 one, iOS 26.2) `blocks_in_use` of the default zone rises by one for each
     * datagram Network.framework delivers while the bytes in use stay flat: 1,000,998 more blocks after one million datagrams, and 1,579 blocks
     * by enumerating the zone, `heap` and `leaks` (no leak) before and after. The count is wrong there, and nothing is kept.
     */
    private val keptBlocks: Long get() = if (blockBytes <= 0) 0 else minOf(blocks, blockBytes / MIN_BLOCK_BYTES)

    val nothingKept: Boolean get() = keptBlocks * ONE_IN < operations && objects * ONE_IN < operations

    override fun compareTo(other: Growth): Int = maxOf(keptBlocks, objects).compareTo(maxOf(other.keptBlocks, other.objects))

    override fun toString(): String =
        "$operations operations left ${each(blocks)} blocks of malloc (${each(blockBytes)} B) and ${each(objects)} Kotlin objects each"

    private fun each(total: Long): Double = total * 100 / operations / 100.0

    companion object {
        /** More than any window's. */
        val Unbounded = Growth(1, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)

        private const val ONE_IN = 2

        /** The least a live block of `malloc` takes: its own quantum, on every Apple platform of ours. */
        private const val MIN_BLOCK_BYTES = 16L
    }
}

/**
 * Runs [operations] of a kind once for what they make for good (queues, pools, caches), then in [WINDOWS] windows, and answers the window
 * that left the least alive. What each operation leaves is in every window; what another thread was late to let go of, or made once, is
 * not. [run] returns when its operations are over, their completions included.
 *
 * A window that seems to keep something is asked again with [MORE] times the operations: what each operation leaves is then left [MORE] times,
 * and the process's own is not. (CI's iOS 26.2 simulator, run 52952811095: 10.6 B an echo in 4,000, where a block is 16; none on macOS and iOS 26.5.)
 */
internal inline fun growthOf(
    operations: Int,
    run: (Int) -> Unit,
): Growth {
    run(operations)
    var each = operations
    var least = Growth.Unbounded
    repeat(2) {
        var from = LiveMemory.settled()
        least = Growth.Unbounded
        repeat(WINDOWS) {
            run(each)
            val to = LiveMemory.settled()
            least = minOf(least, Growth(each, from, to))
            from = to
        }
        if (least.nothingKept) return least
        println("[live memory] asked again with $MORE times the operations: $least")
        each = operations * MORE
    }
    return least
}

internal const val MORE = 4

internal const val WINDOWS = 3

/**
 * What [operations] of a kind leave on their thread for the end of its turn: what went with the turn's pool, and nothing of what other
 * threads still hold. After as many that are not counted.
 */
internal inline fun putAsideBy(
    operations: Int,
    run: (Int) -> Unit,
): Growth {
    run(operations)
    val before =
        autoreleasepool {
            run(operations)
            LiveMemory.settled()
        }
    return Growth(operations, LiveMemory.settled(), before)
}
