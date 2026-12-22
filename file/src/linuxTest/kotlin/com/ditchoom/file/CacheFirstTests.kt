@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EIO
import platform.posix.EOPNOTSUPP
import platform.posix.O_RDONLY
import platform.posix.open
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What is in memory is read where it is asked for; what is not goes to the lane, and the caller sees one read. */
class CacheFirstTests {
    /** A lane that does nothing until it is told to. */
    private class Asleep : CoroutineDispatcher() {
        val asked = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = asked.addLast(block)

        fun work() {
            while (asked.isNotEmpty()) asked.removeFirst().run()
        }
    }

    /** Answers each read with the next of [answers]: a count, whose bytes are `c`, or a negative `errno`. */
    private class Scripted(
        vararg answers: Int,
    ) : CachedReads {
        private val left = ArrayDeque(answers.toList())
        val places = ArrayList<Long>()

        override fun read(
            fd: Int,
            at: Long,
            into: Long,
            count: Int,
        ): Long {
            places += at
            val answer = left.removeFirst()
            for (i in 0 until answer) into.toCPointer<ByteVar>()!![i] = 'c'.code.toByte()
            return answer.toLong()
        }
    }

    private suspend fun file(text: String): FilePath {
        val path = FilePath.of("${newTempDir()}/f").fold({ it }, { error("$it") })
        FileSystem.System.write(path, Create.New) { write(FilePosition.Start, text.toReadBuffer()) }.fold({ }, { error("$it") })
        return path
    }

    private val room get() = BufferFactory.managed().allocate(8.bytes)

    private fun handle(
        path: FilePath,
        lane: CoroutineDispatcher,
    ) = PosixHandle(path, open(path.text, O_RDONLY), FileLane(lane, capacity = 4))

    @Test
    fun whatIsInMemoryNeedsNoLane() =
        runTest {
            val asleep = Asleep()
            val handle = handle(file("0123456789"), asleep)
            val reads = readsOf(handle)
            val into = room
            // Just written, so it is in memory. The lane never runs: a read that needed it would not come back.
            assertEquals(8, reads.read(FilePosition.Start, into).fold({ it.count }, { error("$it") }))
            into.resetForRead()
            assertEquals("01234567", into.readText(8))
            into.position(0)
            into.setLimit(8)
            assertEquals(2, reads.read(FilePosition.Start + 8.bytes, into).fold({ it.count }, { error("$it") }), "the end is no miss")
            assertTrue(reads.read(FilePosition.Start + 10.bytes, room).fold({ it.isEnd }, { error("$it") }))
            assertTrue(asleep.asked.isEmpty())
            handle.closeHandle().fold({ }, { error("$it") })
            assertEquals(FileFailure.Closed, reads.read(FilePosition.Start, room).fold({ error("read") }, { it }))
        }

    /** Such a read never suspends, so nothing else would tell a caller in a loop that it was cancelled. */
    @Test
    fun aCancelledCallerGetsNoMoreOfWhatIsInMemory() =
        runTest {
            val handle = handle(file("0123456789"), Asleep())
            val reads = readsOf(handle)
            var read = 0
            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repeat(3) {
                        reads.read(FilePosition.Start, room).fold({ read++ }, { error("$it") })
                        coroutineContext.cancel()
                    }
                }
            assertTrue(caller.isCancelled)
            assertEquals(1, read, "reads after the cancellation")
            handle.closeHandle().fold({ }, { error("$it") })
        }

    @Test
    fun whatIsNotInMemoryWaitsForTheLaneAndFollowsWhatWas() =
        runTest {
            val asleep = Asleep()
            val handle = handle(file("0123456789"), asleep)
            for (answers in listOf(intArrayOf(-EAGAIN), intArrayOf(3, -EAGAIN), intArrayOf(-EINTR, 1, 2, -EAGAIN))) {
                val cached = answers.filter { it > 0 }.sum()
                val cache = Scripted(*answers)
                val into = room
                val read =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        CacheFirst(handle, LaneReads(handle), cache).read(FilePosition.Start + 1.bytes, into)
                    }
                assertFalse(read.isCompleted, "it answered without the bytes that are not in memory")
                assertEquals(1, asleep.asked.size)
                asleep.work()
                assertEquals(8, read.await().fold({ it.count }, { error("$it") }))
                into.resetForRead()
                assertEquals("c".repeat(cached) + "12345678".substring(cached), into.readText(8))
                assertEquals(1L + cached, cache.places.last(), "each asks where the last one ended")
            }
            handle.closeHandle().fold({ }, { error("$it") })
        }

    @Test
    fun aVolumeWithoutSuchReadsIsAskedOnce() =
        runTest {
            val handle = handle(file("0123456789"), kotlinx.coroutines.Dispatchers.Default)
            // A second question would find no answer left and throw.
            val reads = CacheFirst(handle, LaneReads(handle), Scripted(-EOPNOTSUPP))
            repeat(3) { assertEquals(8, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") })) }
            handle.closeHandle().fold({ }, { error("$it") })
        }

    @Test
    fun aFailureBehindBytesThatCameIsTheNextReadsToMeet() =
        runTest {
            val handle = handle(file("0123456789"), kotlinx.coroutines.Dispatchers.Default)
            val broken = Reads { _, _ -> Outcome.failed(failureOf(EIO, handle.path)) }
            val reads = CacheFirst(handle, broken, Scripted(5, -EAGAIN, -EAGAIN))
            assertEquals(5, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") }))
            assertIs<FileFailure.Os>(reads.read(FilePosition.Start + 5.bytes, room).fold({ error("read") }, { it }))
            handle.closeHandle().fold({ }, { error("$it") })
        }
}
