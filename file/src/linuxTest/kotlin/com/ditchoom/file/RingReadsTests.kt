@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.SocketSeat
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.EAGAIN
import platform.posix.EBUSY
import platform.posix.EIO
import platform.posix.ENOMEM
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
import kotlin.time.Duration.Companion.seconds

/** Reads that are not in memory, on the ring the sockets are on while there is one. */
class RingReadsTests {
    private class Answering(
        private val answer: Int,
    ) : SocketRing {
        var asked = 0

        override fun isTurning() = true

        override suspend fun read(
            fd: Int,
            at: Long,
            into: Long,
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
        ): Outcome<ReadAt, Failure> {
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
            handle.closeHandle().fold({ }, { error("$it") })
        }

    @Test
    fun whatTheRingRefusesTheLaneReadsAndWhatTheFileRefusesItDoesNot() =
        runBlocking {
            val handle = handle(file("0123456789"))
            for (code in listOf(ENOSYS, EBUSY, EAGAIN, ENOMEM)) {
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
            handle.closeHandle().fold({ }, { error("$it") })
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
                handle.closeHandle().fold({ }, { error("$it") })
                assertEquals(FileFailure.Closed, reads.read(FilePosition.Start, room).fold({ error("read") }, { it }))
                assertEquals(-1, platform.posix.fcntl(ends.first, platform.posix.F_GETFD), "the descriptor is closed once no read uses it")
            } finally {
                close(ends.second)
                socket.close()
            }
        }

    /** Runs [use] with a file that answers no read until something is written to the second descriptor, and a socket counted open. */
    private suspend fun besideASocket(use: suspend (stuck: Int, writeEnd: Int, socket: SocketSeat) -> Unit) {
        val ends =
            memScoped {
                val both = allocArray<IntVar>(2)
                check(pipe(both) == 0)
                both[0] to both[1]
            }
        val socket = IoUringManager.onSocketOpened()
        try {
            use(ends.first, ends.second, socket)
        } finally {
            socket.close()
            close(ends.first)
            close(ends.second)
        }
    }

    private fun write8(fd: Int) = memScoped { check(platform.posix.write(fd, "01234567".cstr.ptr, 8uL) == 8L) }

    @Test
    fun theRingTakes64ReadsAtOnceAndTellsTheNextThatItIsFull() =
        runBlocking {
            besideASocket { stuck, _, _ ->
                memScoped {
                    val memory = allocArray<ByteVar>(8L * (ProcessRing.MOST_READS + 1))

                    fun CoroutineScope.readInto(place: Int) =
                        async(start = CoroutineStart.UNDISPATCHED) { ProcessRing.read(stuck, 0, memory.rawValue.toLong() + 8L * place, 8) }
                    val taken = List(ProcessRing.MOST_READS) { this@runBlocking.readInto(it) }
                    assertEquals(ProcessRing.MOST_READS, IoUringManager.activeFileReads)
                    val oneMore = this@runBlocking.readInto(ProcessRing.MOST_READS)
                    assertTrue(oneMore.isCompleted, "it was put on the ring")
                    assertEquals(-EBUSY, oneMore.await())
                    assertFalse(taken.any { it.isCompleted })
                    // One leaves, and there is a place again.
                    taken.first().cancelAndJoin()
                    val next = this@runBlocking.readInto(0)
                    assertFalse(next.isCompleted, "its place was not given back")
                    (taken + next).forEach { it.cancelAndJoin() }
                }
            }
            assertEquals(0, IoUringManager.activeFileReads)
        }

    @Test
    fun theRingTakesNoMoreBytesAtOnceThanItsThreadCopiesQuickly() =
        runBlocking {
            besideASocket { stuck, _, _ ->
                val memory = BufferFactory.deterministic().allocate(ProcessRing.MOST_BYTES.bytes + 1.bytes)
                memory.withNativeAddress { address, _ ->
                    fun CoroutineScope.ask(count: Int) =
                        async(start = CoroutineStart.UNDISPATCHED) { ProcessRing.read(stuck, 0, address, count) }
                    val most = ProcessRing.MOST_BYTES.toInt()
                    assertTrue(ask(most + 1).isCompleted, "a large read is never the ring's")
                    val taken = listOf(ask(most - 8), ask(8))
                    val oneMore = ask(1)
                    assertTrue(oneMore.isCompleted, "it was put on the ring")
                    assertEquals(-EBUSY, oneMore.await())
                    assertFalse(taken.any { it.isCompleted })
                    taken.forEach { it.cancelAndJoin() }
                }
                memory.freeIfNeeded()
            }
        }

    /** The caller has no thread of its own, so what it does after the read runs on the thread of the ring that gave the bytes. */
    @Test
    fun aReadWhoseCallerGoesOnInlineEndsAfterTheLastSocketClosed() =
        runBlocking {
            besideASocket { stuck, writeEnd, socket ->
                val handle = handle(FilePath.of("/pipe").fold({ it }, { error("$it") }), fd = platform.posix.dup(stuck))
                val got = CompletableDeferred<Int>()
                launch(Dispatchers.Unconfined) {
                    got.complete(
                        RingReads(
                            handle,
                            LaneReads(handle),
                            ProcessRing,
                        ).read(FilePosition.Start, room).fold({ it.count }, { error("$it") }),
                    )
                    handle.closeHandle().fold({ }, { error("$it") })
                }
                val sockets = IoUringManager.activeSockets
                socket.close()
                assertEquals(sockets - 1, IoUringManager.activeSockets, "a read is no socket")
                write8(writeEnd)
                assertEquals(8, withTimeout(10.seconds) { got.await() })
                // The ring still turns, or a new one does.
                assertEquals(0, withTimeout(10.seconds) { IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } })
            }
            assertEquals(0, IoUringManager.activeFileReads)
        }

    /** A number that was let go names the next file somebody opens. */
    @Test
    fun aCloseLeavesTheDescriptorToTheReadThatIsUnderWay() =
        runBlocking {
            besideASocket { stuck, writeEnd, _ ->
                val fd = platform.posix.dup(stuck)
                val threads = HeldLane()
                val handle = PosixHandle(FilePath.of("/pipe").fold({ it }, { error("$it") }), fd, FileLane(threads, capacity = 4))
                val into = room
                val read =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        RingReads(
                            handle,
                            LaneReads(handle),
                            ProcessRing,
                        ).read(FilePosition.Start, into).fold({ it.count }, { error("$it") })
                    }
                handle.closeHandle().fold({ }, { error("$it") })
                assertTrue(platform.posix.fcntl(fd, platform.posix.F_GETFD) >= 0, "the descriptor was closed under a read")
                write8(writeEnd)
                assertEquals(8, withTimeout(10.seconds) { read.await() })
                assertEquals(1, threads.waiting, "the last call has it closed, on the lane")
                threads.runAll()
                assertEquals(-1, platform.posix.fcntl(fd, platform.posix.F_GETFD))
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
                handle.closeHandle().fold({ }, { error("$it") })
            }
        }
}
