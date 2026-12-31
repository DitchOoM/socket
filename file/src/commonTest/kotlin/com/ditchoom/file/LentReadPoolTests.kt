@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.pathOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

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

    /** The block of a file that streams it need not read to the end: what the stream holds then goes back with the file. */
    @Test
    fun aStreamLeftWithBytesUnreadGivesThemBackWhenTheBlockEnds() =
        runTest {
            val fake = FakeFileSystem()
            // More than one chunk, so that a read of more than one joins them in a buffer of its own.
            fake.put(pathOf("/l"), "0123456789".repeat(10_000))
            val memory = CountingMemory()

            suspend fun ReadScope.leaves(): Outcome<Unit, Failure> {
                reader(memory = memory).read { readByte() }.fold({ }, { error("$it") })
                reader(memory = memory).read(atLeast = 65_537) { readByte() }.fold({ }, { error("$it") })
                assertTrue(memory.out > 0, "the streams hold what was not read")
                return Outcome.Ok
            }
            fake.system.read(pathOf("/l")) { leaves() }.fold({ }, { error("$it") })
            assertEquals(0, memory.out, "after a block that read")
            fake.system.write(pathOf("/l")) { leaves() }.fold({ }, { error("$it") })
            assertEquals(0, memory.out, "after a block that wrote")
            assertFailsWith<IllegalStateException> {
                fake.system.read<Unit>(pathOf("/l")) {
                    leaves()
                    error("the block")
                }
            }
            assertEquals(0, memory.out, "after a block that threw")
        }

    /** A file that stays open for long keeps no stream that is done. */
    @Test
    fun aStreamThatCameToItsEndIsNotKeptByTheFile() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(pathOf("/l"), "0123456789".repeat(10_000))
            fake.system
                .read(pathOf("/l")) {
                    val streams = (this as EndsStreams).streams
                    repeat(3) { assertSame(End.PeerFinished, reader().readEach { skip() }) }
                    assertEquals(0, streams.size, "streams read to their end")
                    reader().read { readByte() }.fold({ }, { error("$it") })
                    assertEquals(1, streams.size, "one left with bytes unread")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aStreamKeptPastItsBlockEndsAsClosedAndTakesNoMemory() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(pathOf("/l"), "0123456789")
            val memory = CountingMemory()
            val kept =
                fake.system
                    .read(pathOf("/l")) {
                        val begun = reader(memory = memory)
                        begun.read { readByte() }.fold({ }, { error("$it") })
                        Outcome.ok(listOf(begun, reader(memory = memory)))
                    }.fold({ it }, { error("$it") })
            for (stream in kept) assertIs<End.WeClosed>(stream.read { readByte() }.fold({ null }, { it }))
            assertEquals(0, memory.out)
        }

    /** A sink has no end of its own at which it could give memory back, so it builds in the shared pool, which has it back after each write. */
    @Test
    fun aSinkKeepsNoMemoryOfItsOwn() =
        runTest {
            val system = FakeFileSystem().system
            system
                .write(pathOf("/w")) {
                    assertSame(BufferPool.io, writer().scopedSends.memory)
                    writer().write { writeByte(1) }
                }.fold({ }, { error("$it") })
            system
                .append(pathOf("/w")) {
                    assertSame(BufferPool.io, appender().scopedSends.memory)
                    appender().write { writeByte(1) }
                }.fold({ }, { error("$it") })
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
