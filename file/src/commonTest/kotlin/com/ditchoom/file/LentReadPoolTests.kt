@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A read that lends bytes in place takes a run of the shared pool and gives it back, however many reads there are. */
class LentReadPoolTests {
    /**
     * The pool's own count: once its idle runs are trimmed, every slab with no run out is gone, so a run still idle is in a slab
     * some run is out of. A chunk a read kept for the next one would leave its slab, 15 idle runs, behind.
     */
    @Test
    fun aLentReadLeavesNoRunOutOfThePool() =
        runTest {
            val fs = FakeFileSystem().system
            val dir = FilePath.of("/scratch").fold({ it }, { error("$it") })
            fs.createDirectories(dir).fold({ }, { error("$it") })
            val path = FilePath.of("/scratch/l").fold({ it }, { error("$it") })
            fs.write(path, Create.New) { write(FilePosition.Start, "0123456789".toReadBuffer()) }.fold({ }, { error("$it") })
            repeat(3) {
                fs
                    .read(path) {
                        assertEquals("345", read(FilePosition.Start + 3.bytes, 3.bytes) { readString(3) }.fold({ it }, { error("$it") }))
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            }
            BufferPool.io.trim(ByteCount.ZERO)
            assertEquals(0, BufferPool.io.stats().currentPoolSize, "idle runs left only in a slab a run is still out of")
        }
}
