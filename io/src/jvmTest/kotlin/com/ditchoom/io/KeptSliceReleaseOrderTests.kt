@file:OptIn(InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every order in which the pool's close and the two last releases of a chunk with two kept slices can meet gives the run
 * back, with the spare slices' views freed by whoever frees the chunk: a slice is pushed spare before its holder is dropped,
 * so the last holder's free sees every slice, and a chunk is freed only when nobody holds it, so no slice is open then.
 */
class KeptSliceReleaseOrderTests {
    private fun order(steps: List<String>) {
        val runs = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 1024.bytes, factory = BufferFactory.Default)
        val chunks = ReceiveChunkPool(1024, 2, FactoryChunkMemory(runs)) { }
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText("abcdef")
        val a: ByteSegments = chunk.keep(0, 3)
        val b: ByteSegments = chunk.keep(3, 3)
        // The link lets go of the chunk it read into; the two slices hold it from here.
        chunk.release()
        for (step in steps) {
            when (step) {
                "a" -> a.close()
                "b" -> b.close()
                "close" -> chunks.close()
            }
        }
        val out = runs.stats().let { it.poolMisses - it.currentPoolSize }
        assertEquals(0L, out, "order $steps left the run out")
    }

    @Test
    fun everyOrderOfTheTwoReleasesAndTheClose() {
        val steps = listOf("a", "b", "close")

        fun permutations(rest: List<String>): List<List<String>> =
            if (rest.isEmpty()) listOf(emptyList()) else rest.flatMap { first -> permutations(rest - first).map { listOf(first) + it } }
        for (p in permutations(steps)) order(p)
    }
}
