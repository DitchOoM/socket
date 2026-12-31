package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** [readWhole] gives a small file in one buffer of the file system's memory, the caller's to free, and keeps none of its own. */
class WholeFileTests {
    private val memory = CountingMemory()
    private val files = FakeFileSystem().system.withBufferFactory(memory)
    private val path = path("certificate.pem")

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private suspend fun holding(content: String) =
        files
            .write(path, Create.New) {
                if (content.isEmpty()) Outcome.Ok else write(FilePosition.Start, content.toReadBuffer())
            }.fold({ }, { error("$it") })

    private suspend fun failure(atMost: Int): Failure = files.readWhole(path, atMost.bytes).fold({ fail("read: $it") }, { it })

    @Test
    fun aFileIsReadWholeUpToTheLimit() =
        runTest {
            holding("0123456789")
            val whole = files.readWhole(path, atMost = 10.bytes).fold({ it }, { fail("$it") })
            assertEquals("0123456789", whole.readText(whole.remaining()))
            assertEquals(1, memory.out, "the buffer is the caller's")
            whole.freeIfNeeded()
            assertEquals(0, memory.out)
        }

    @Test
    fun anEmptyFileIsAnEmptyBuffer() =
        runTest {
            holding("")
            val whole = files.readWhole(path, atMost = 1.bytes).fold({ it }, { fail("$it") })
            assertEquals(0, whole.remaining())
            whole.freeIfNeeded()
            assertEquals(0, memory.out)
        }

    @Test
    fun aFileOverTheLimitIsLargerThanAskedAndNothingIsRead() =
        runTest {
            holding("0123456789")
            val why = assertIs<FileFailure.LargerThanAsked>(failure(atMost = 9))
            assertEquals(10L to 9L, why.size to why.max)
            assertEquals(0, memory.out)
        }

    @Test
    fun aMissingFileIsNamed() =
        runTest {
            assertEquals(path, assertIs<FileFailure.NotFound>(failure(atMost = 9)).path)
            assertEquals(0, memory.out)
        }

    /** The files of `/proc` say they are empty. One more byte a try made as many tries as bytes, each reading all of it again. */
    @Test
    fun aFileThatDoesNotTellItsSizeIsReadInAFewTries() =
        runTest {
            val content = "0123456789".repeat(100)
            holding(content)
            val fake = files.engine
            val untold =
                FileSystem(
                    object : FileEngine by fake {
                        override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> =
                            fake.openRead(path).fold({ Outcome.ok(Untold(it)) }, { Outcome.failed(it) })
                    },
                )
            val before = memory.given
            val whole = untold.readWhole(path, atMost = 1000.bytes).fold({ it }, { fail("$it") })
            assertEquals(content, whole.readText(whole.remaining()))
            whole.freeIfNeeded()
            assertTrue(memory.given - before <= 12, "${memory.given - before} buffers for 1000 bytes")
            assertEquals(
                1000L,
                assertIs<FileFailure.LargerThanAsked>(untold.readWhole(path, 999.bytes).fold({ fail("read") }, { it })).size,
            )
            assertEquals(0, memory.out)
        }

    private class Untold(
        private val real: ReadScope,
    ) : ReadScope by real {
        override suspend fun size(): Outcome<ByteCount, FileNotRead> = Outcome.ok(ByteCount.ZERO)
    }
}
