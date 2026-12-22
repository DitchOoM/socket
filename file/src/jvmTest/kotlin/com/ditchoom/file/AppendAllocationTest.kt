@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What an append allocates: the hop to the file lane, nothing for the bytes, and for a buffer only the 40 B with which the JDK keeps one that
 * lives in an `Arena` (as ours do on 21 and later) alive during its `writev`; a plain direct buffer costs it 0 B. So the buffers are not
 * copied together, and this module makes nothing of its own for one. The lane here runs on the calling thread, so
 * that one thread's count is all of it. `jvmAllocationC1Test` runs it again with C2 off.
 */
class AppendAllocationTest {
    private object HereAndNow : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    private fun buffers(
        count: Int,
        size: Int,
    ): List<PlatformBuffer> =
        List(count) {
            BufferFactory.Default.allocate(size.bytes).also { buffer ->
                repeat(size) { buffer.writeByte(1) }
                buffer.resetForRead()
            }
        }

    @Test
    fun aGatherCostsTheHopAndTheJdksHoldOnEachBufferAndNothingForTheBytes() =
        runBlocking {
            val file = Files.createTempFile("append-allocation", null)
            try {
                val path = FilePath.of(file.toString()).fold({ it }, { error("$it") })
                val stream = FileOutputStream(file.toFile(), true)
                val scope = JvmAppendScope(path, stream.channel, FileLane(HereAndNow, capacity = 4), StreamCursor(stream), BufferPool.io)
                val id = Thread.currentThread().id

                suspend fun perAppend(parts: List<PlatformBuffer>): Long {
                    suspend fun round() =
                        repeat(OPS) {
                            for (part in parts) part.position(0)
                            scope.append(parts).fold({ }, { error("$it") })
                        }
                    repeat(WARM_UP) { round() }
                    return List(ROUNDS) {
                        val before = AllocationWindows.allocatedBytes(id)
                        round()
                        AllocationWindows.allocatedBytes(id) - before
                    }.min() / OPS
                }
                val two = buffers(2, 150)
                val many = buffers(16, 150)
                val large = buffers(2, 32 * 1024)
                val costs = listOf(two, many, large).map { perAppend(it) }
                println(
                    "file AppendScope.append(List): 2 x 150 B ${costs[0]} B/op, 16 x 150 B ${costs[1]} B/op, 2 x 32 KiB ${costs[2]} B/op",
                )
                assertTrue(costs[0] <= HOP_BYTES + 2 * JDK_BYTES_A_BUFFER, "2 x 150 B: $costs")
                assertTrue(costs[1] <= HOP_BYTES + 16 * JDK_BYTES_A_BUFFER, "16 x 150 B: $costs")
                assertTrue(costs[2] <= HOP_BYTES + 2 * JDK_BYTES_A_BUFFER, "2 x 32 KiB: $costs")
                (two + many + large).forEach { it.freeIfNeeded() }
                scope.close().fold({ }, { error("$it") })
            } finally {
                Files.delete(file)
            }
        }

    private companion object {
        // Measured with C2 off, where nothing is scalar-replaced: 520 B for two buffers, 1,080 B for sixteen. C2: 432 B and 960 B.
        const val HOP_BYTES = 440L
        const val JDK_BYTES_A_BUFFER = 40L
        const val OPS = 500
        const val WARM_UP = 20
        const val ROUNDS = 8
    }
}
