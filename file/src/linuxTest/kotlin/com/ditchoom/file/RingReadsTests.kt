@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.EBUSY
import platform.posix.EIO
import platform.posix.ENOSYS
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.open
import platform.posix.pipe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Reads that are not in memory, on the ring the sockets are on while there is one. */
class RingReadsTests {
    private class Answering(
        private val answer: Int,
        override val isTurning: Boolean = true,
    ) : SocketRing {
        var asked = 0

        override suspend fun read(
            fd: Int,
            at: Long,
            into: CPointer<ByteVar>?,
            count: Int,
        ): Int {
            asked++
            return answer
        }
    }

    /** The lane, which counts what it is asked. */
    private class Counting(
        private val lane: Reads,
    ) : Reads {
        var asked = 0

        override suspend fun read(
            at: FilePosition,
            into: com.ditchoom.buffer.WriteBuffer,
        ): Outcome<ReadAt> {
            asked++
            return lane.read(at, into)
        }
    }

    private suspend fun file(text: String): FilePath {
        val path = FilePath.of("${newTempDir()}/f").fold({ it }, { error("$it") })
        FileSystem.System.write(path, Create.New) { write(FilePosition.Start, text.toReadBuffer()) }.fold({ }, { error("$it") })
        return path
    }

    private fun handle(
        path: FilePath,
        fd: Int = open(path.text, O_RDONLY),
        capacity: Int = 4,
    ) = PosixHandle(path, fd, FileLane(Dispatchers.Default, capacity))

    private val room get() = BufferFactory.managed().allocate(8.bytes)

    @Test
    fun whileASocketIsOpenTheRingReadsAndNoThreadWaits() =
        runBlocking {
            val handle = handle(file("0123456789"))
            val lane = Counting(LaneReads(handle))
            val reads = RingReads(handle, lane, ProcessRing)
            val sockets = IoUringManager.activeSockets
            val socket = IoUringManager.onSocketOpened()
            try {
                val into = room
                assertEquals(8, reads.read(FilePosition.Start + 1.bytes, into).fold({ it.count }, { error("$it") }))
                into.resetForRead()
                assertEquals("12345678", into.readText(8))
                assertEquals(1, reads.read(FilePosition.Start + 9.bytes, room).fold({ it.count }, { error("$it") }))
                assertTrue(reads.read(FilePosition.Start + 10.bytes, room).fold({ it.isEnd }, { error("$it") }))
                assertEquals(0, lane.asked)
                assertEquals(sockets + 1, IoUringManager.activeSockets, "a read leaves nothing counted")
            } finally {
                socket.close()
            }
            if (sockets == 0) {
                assertEquals(8, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") }))
                assertEquals(1, lane.asked, "no socket, no ring: the lane reads")
                assertEquals(0, IoUringManager.liveRings, "and none was made for a file")
            }
            handle.closeHandle()
        }

    @Test
    fun whatTheRingRefusesTheLaneReadsAndWhatTheFileRefusesItDoesNot() =
        runBlocking {
            val handle = handle(file("0123456789"))
            for (code in listOf(ENOSYS, EBUSY)) {
                val lane = Counting(LaneReads(handle))
                assertEquals(
                    8,
                    RingReads(handle, lane, Answering(-code)).read(FilePosition.Start, room).fold({ it.count }, { error("$it") }),
                )
                assertEquals(1, lane.asked)
            }
            val lane = Counting(LaneReads(handle))
            assertIs<FileFailure.Os>(
                RingReads(handle, lane, Answering(-EIO)).read(FilePosition.Start, room).fold({ error("read") }, { it }),
            )
            assertEquals(0, lane.asked)
            handle.closeHandle()
        }

    /** A pipe nobody writes to is a drive that does not answer. */
    @Test
    fun aDriveThatDoesNotAnswerHoldsUpNeitherTheRingNorACancellationNorTheClose() =
        runBlocking {
            val ends =
                memScoped {
                    val both = allocArray<IntVar>(2)
                    check(pipe(both) == 0)
                    both[0] to both[1]
                }
            val path = FilePath.of("/pipe").fold({ it }, { error("$it") })
            val handle = handle(path, fd = ends.first, capacity = 2)
            val reads = RingReads(handle, LaneReads(handle), ProcessRing)
            val socket = IoUringManager.onSocketOpened()
            try {
                val stuck =
                    List(
                        2,
                    ) {
                        launch(
                            Dispatchers.Default,
                            start = CoroutineStart.UNDISPATCHED,
                        ) { reads.read(FilePosition.Start, room).fold({ }, { }) }
                    }
                assertEquals(FileFailure.Busy, reads.read(FilePosition.Start, room).fold({ error("a third place") }, { it }))
                repeat(100) { assertEquals(0, IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }) }
                assertFalse(stuck.any { it.isCompleted })
                stuck.forEach { it.cancelAndJoin() }
                handle.closeHandle()
                assertEquals(FileFailure.Closed, reads.read(FilePosition.Start, room).fold({ error("read") }, { it }))
                assertEquals(-1, platform.posix.fcntl(ends.first, platform.posix.F_GETFD), "the descriptor is closed once no read uses it")
            } finally {
                close(ends.second)
                socket.close()
            }
        }

    @Test
    fun manyReadsAtOnceEachGetTheirOwnBytes() =
        runBlocking<Unit> {
            val text = (0 until 20_000).joinToString("") { (it % 10).toString() }
            val handle = handle(file(text), capacity = 256)
            val reads = RingReads(handle, LaneReads(handle), ProcessRing)
            val socket = IoUringManager.onSocketOpened()
            try {
                List(200) { n ->
                    async(Dispatchers.Default) {
                        val into = room
                        assertEquals(8, reads.read(FilePosition.Start + (n * 97).bytes, into).fold({ it.count }, { error("$it") }))
                        into.resetForRead()
                        assertEquals(text.substring(n * 97, n * 97 + 8), into.readText(8))
                    }
                }.awaitAll()
            } finally {
                socket.close()
                handle.closeHandle()
            }
        }
}
