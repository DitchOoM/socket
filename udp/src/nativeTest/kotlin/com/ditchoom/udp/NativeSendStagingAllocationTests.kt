@file:OptIn(NativeRuntimeApi::class, ExperimentalForeignApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.withNativeAddress
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A send of a buffer with no memory of its own to hand out (a composite) is staged into a pooled native buffer, so it
 * allocates no more Kotlin objects than a send straight from native memory: the staging is taken from and returned to
 * the pool, not allocated per send. (buffer's `withNativeAddress` would stage it into a fresh allocation each time.)
 * An empty window is staged the same way. Counted as a differential, so a debug test binary is as good as the release one.
 */
class NativeSendStagingAllocationTests {
    private val payload = ByteArray(1200) { it.toByte() }

    /** A view with neither native nor managed memory access: what a composite buffer looks like to a send. */
    private class NoMemory(
        inner: ReadBuffer,
    ) : ReadBuffer by inner

    private fun filled(heap: Boolean): PlatformBuffer =
        (if (heap) BufferFactory.managed() else BufferFactory.deterministic()).allocate(payload.size.bytes).apply {
            writeBytes(payload, 0, payload.size)
            resetForRead()
        }

    @Test
    fun aStagedSendAllocatesNothingBeyondTheCopy() {
        val native = filled(heap = false)
        val composite = NoMemory(filled(heap = true))
        val empty = filled(heap = true).apply { position(limit()) }
        val held = BufferFactory.deterministic().allocate(payload.size.bytes)
        try {
            val direct = objectsPerSend { native.withNativeWindow { it } }
            // What copying this view costs on its own, into a native buffer already in hand: the floor of any staging.
            val copy =
                objectsPerSend {
                    held.position(0)
                    val start = composite.position()
                    held.write(composite)
                    composite.position(start)
                }
            val staged = objectsPerSend { composite.withNativeWindow { it } }
            val fresh = objectsPerSend { composite.withNativeAddress { address, _ -> address } }
            val emptied = objectsPerSend { empty.withNativeWindow { it } }
            println(
                "[send staging] objects/send: native direct $direct, copy floor $copy, composite pooled-staged $staged, " +
                    "composite staged by withNativeAddress $fresh, empty $emptied",
            )
            assertTrue(
                staged <= copy + direct,
                "a composite send allocated $staged objects: the copy alone is $copy, a native send $direct",
            )
            assertTrue(emptied <= direct, "an empty send allocated $emptied objects, a native one $direct")
        } finally {
            native.freeNativeMemory()
            held.freeNativeMemory()
        }
    }

    @Test
    fun theStagedBytesAreTheWindowAndThePositionIsUntouched() {
        val composite = NoMemory(filled(heap = true))
        composite.position(10)
        var first: Byte = 0
        composite.withNativeWindow { first = it!![0] }
        assertEquals(10, composite.position())
        assertEquals(payload[10], first)
    }

    /** The fewest objects a send allocated over [ROUNDS] windows of [OPS], the collector held to explicit collections. */
    private fun objectsPerSend(send: () -> Unit): Long {
        repeat(OPS) { send() }
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            var fewest = Long.MAX_VALUE
            var windows = 0
            while (windows < ROUNDS) {
                GC.collect()
                val start = checkNotNull(GC.lastGCInfo)
                repeat(OPS) { send() }
                GC.collect()
                val end = checkNotNull(GC.lastGCInfo)
                if (end.epoch != start.epoch + 1) continue
                windows++
                val found = end.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }
                val kept = start.sweepStatistics.values.sumOf { it.keptCount }
                fewest = minOf(fewest, found - kept)
            }
            return fewest / OPS
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
        }
    }

    private companion object {
        const val OPS = 1_000
        const val ROUNDS = 5
        const val HELD_OFF = 2L shl 30
    }
}
