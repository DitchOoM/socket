@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.posix.O_RDONLY
import platform.posix.open
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [CacheFirst] with the real kernel: what was just written is read where it is asked for. */
class KernelCacheTests {
    /** The close waits for the lane, whose threads are the test's to run. */
    private suspend fun PosixHandle.closeOn(threads: HeldLane) =
        coroutineScope { threads.finish(launch { closeHandle().fold({ }, { error("$it") }) }) }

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
            val asleep = HeldLane()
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
            assertEquals(0, asleep.waiting)
            handle.closeOn(asleep)
            assertEquals(FileFailure.Closed, reads.read(FilePosition.Start, room).fold({ error("read") }, { it }))
        }

    /** Such a read never suspends, so nothing else would tell a caller in a loop that it was cancelled. */
    @Test
    fun aCancelledCallerGetsNoMoreOfWhatIsInMemory() =
        runTest {
            val asleep = HeldLane()
            val handle = handle(file("0123456789"), asleep)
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
            handle.closeOn(asleep)
        }
}
