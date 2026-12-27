@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.pathOf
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

    @Test
    fun eachLentReadUsesTheFactoryItWasGivenAndNoOthersMemory() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(pathOf("/l"), "0123456789")
            val path = FilePath.of("/l").fold({ it }, { error("$it") })
            val one = CountingMemory()
            val other = CountingMemory()
            fake.system
                .read(path) {
                    for (memory in listOf(one, other, one, other)) {
                        read(FilePosition.Start, 3.bytes, memory) {
                            assertEquals(1, memory.out)
                            assertEquals("012", readString(3))
                        }.fold({ }, { error("$it") })
                    }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(listOf(2, 0, 2, 0), listOf(one.given, one.out, other.given, other.out))
        }
}
