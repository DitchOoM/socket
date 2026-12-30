@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The read-ahead of a file stream on a real disk: when it starts, that it never cuts a growing file short, and that it ends with its scope. */
class JvmReadAheadTests {
    private val fs = FileSystem.System

    private fun awaitTrue(done: () -> Boolean) {
        repeat(2_000_000_000) {
            if (done()) return
            Thread.onSpinWait()
        }
        error("the read ahead never came")
    }

    private class Counting : BufferFactory by BufferFactory.Default {
        val allocations = AtomicInteger()

        override fun allocate(
            size: com.ditchoom.buffer.ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            allocations.incrementAndGet()
            return BufferFactory.Default.allocate(size, byteOrder)
        }
    }

    private fun pos(at: Long): FilePosition = FilePosition.endOf(at.bytes)

    private fun file(bytes: Int): FilePath {
        val p = Files.createTempFile("read-ahead", ".bin")
        p.toFile().deleteOnExit()
        Files.write(p, ByteArray(bytes) { (it % 251).toByte() })
        return FilePath.of(p.toString()).fold({ it }, { error("$it") })
    }

    private suspend fun ReadScope.chunk(
        at: Long,
        want: Int,
        memory: BufferFactory,
    ): Int {
        val b = readChunk(pos(at), want, memory).fold({ it }, { error("$it") })
        val n = b.remaining()
        b.freeIfNeeded()
        return n
    }

    @Test
    fun aReadAheadStartsAfterTwoReadsInSequenceAndRandomReadsStartNone() =
        runBlocking {
            val memory = Counting()
            val path = file(1 shl 20)
            fs
                .read(path) {
                    // Random access: every read is its own allocation, none is read ahead.
                    chunk(500_000, 4096, memory)
                    chunk(10_000, 4096, memory)
                    chunk(900_000, 4096, memory)
                    chunk(0, 4096, memory)
                    assertEquals(4, memory.allocations.get(), "a read at a position costs nothing extra")
                    // In sequence: the first is plain, the second (the continuation) starts one read ahead.
                    chunk(0, 4096, memory)
                    assertEquals(5, memory.allocations.get())
                    chunk(4096, 4096, memory)
                    awaitTrue { memory.allocations.get() == 7 }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aFileThatGrowsIsReadToItsNewEnd() =
        runBlocking {
            val memory = Counting()
            val path = file(8192)
            var total = 0
            fs
                .write(path) {
                    // Two full reads in sequence, so the third (at the end) is already read ahead and answers the end ...
                    total += chunk(0, 4096, memory)
                    total += chunk(4096, 4096, memory)
                    awaitTrue { memory.allocations.get() == 3 }
                    // ... and then the file grows: that stale end must not stop the stream.
                    write(pos(8192), "grown!".toReadBuffer()).fold({ }, { error("$it") })
                    total += chunk(8192, 4096, memory)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(8192 + 6, total)
        }

    /** The bytes at [at], as text of one letter: what a block filled with one letter holds. */
    private suspend fun ReadScope.letterAt(at: Long): Char {
        val b = readChunk(pos(at), 4096, BufferFactory.Default).fold({ it }, { error("$it") })
        val letters = (b.position() until b.limit()).map { b[it].toInt().toChar() }.toSet()
        b.freeIfNeeded()
        return letters.single()
    }

    /** Two reads in sequence, and the block after them is read ahead and in memory: nothing is left on the lane. */
    private suspend fun WriteScope.readUntilOneIsAhead() {
        letterAt(0)
        letterAt(4096)
        val lane = ((this as BlockWrites).file as JvmWriteScope).lane
        awaitTrue { lane.busy == 0 }
    }

    private fun threeBlocksOfA(): FilePath {
        val path = file(0)
        Files.write(
            java.nio.file.Paths
                .get(path.text),
            ByteArray(3 * 4096) { 'a'.code.toByte() },
        )
        return path
    }

    @Test
    fun aBlockThatIsWrittenAfterItWasReadAheadIsReadAsItWasWritten() =
        runBlocking {
            fs
                .write(threeBlocksOfA()) {
                    readUntilOneIsAhead()
                    write(pos(8192), "b".repeat(4096).toReadBuffer()).fold({ }, { error("$it") })
                    assertEquals('b', letterAt(8192), "a write that was answered is what the next read finds")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aBlockThatIsCutOffAfterItWasReadAheadIsNotRead() =
        runBlocking {
            fs
                .write(threeBlocksOfA()) {
                    readUntilOneIsAhead()
                    truncate(8192.bytes).fold({ }, { error("$it") })
                    val end = readChunk(pos(8192), 4096, BufferFactory.Default)
                    assertTrue(end.fold({ false }, { it === End.PeerFinished }), "the file ends where it was cut")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun theEndIsAnEndWhenTheFileDidNotGrow() =
        runBlocking {
            val memory = Counting()
            val path = file(8192)
            fs
                .read(path) {
                    chunk(0, 4096, memory)
                    chunk(4096, 4096, memory)
                    awaitTrue { memory.allocations.get() == 3 }
                    val end = readChunk(pos(8192), 4096, memory)
                    assertTrue(end.fold({ false }, { it === End.PeerFinished }), "the end is the end")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun closingTheScopeWithAReadAheadPendingLeavesNoDescriptorAndNoMoreReads() =
        runBlocking {
            val unix = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.UnixOperatingSystemMXBean
            val memory = Counting()
            val path = file(1 shl 20)
            repeat(20) {
                fs.read(path) {
                    chunk(0, 65536, memory)
                    chunk(65536, 65536, memory)
                    Outcome.Ok
                }
            }
            val before = unix?.openFileDescriptorCount ?: 0L
            val allocated = memory.allocations.get()
            repeat(200) {
                fs
                    .read(path) {
                        chunk(0, 65536, memory)
                        chunk(65536, 65536, memory)
                        Outcome.Ok // the scope closes with the third chunk still being read ahead, or already read
                    }.fold({ }, { error("$it") })
            }
            val settled = memory.allocations.get()
            assertTrue(settled - allocated <= 200 * 3, "at most the two reads and one read ahead a scope: ${settled - allocated}")
            // A read ahead in flight at close finishes against the closed file and gives its chunk back; the descriptor is released.
            if (unix != null) awaitTrue { unix.openFileDescriptorCount == before }
        }
}
