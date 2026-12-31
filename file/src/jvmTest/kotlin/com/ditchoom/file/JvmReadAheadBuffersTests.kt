@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The buffers of a read ahead: every chunk the factory gives out comes back once, whichever way the stream ends. */
class JvmReadAheadBuffersTests {
    private val fs = FileSystem.System

    private class Tracked(
        private val inner: PlatformBuffer,
        val freed: AtomicInteger,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            freed.incrementAndGet()
            inner.freeNativeMemory()
        }
    }

    private class Tracking : BufferFactory by BufferFactory.Default {
        val given = CopyOnWriteArrayList<AtomicInteger>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val freed = AtomicInteger()
            given += freed
            return Tracked(BufferFactory.Default.allocate(size, byteOrder), freed)
        }

        /** Every chunk given out has been given back, once. Waits for a read ahead that is still finishing. */
        fun assertAllBackOnce() {
            repeat(2_000_000_000) {
                if (given.all { it.get() >= 1 }) {
                    assertTrue(given.all { it.get() == 1 }, "a chunk was given back twice: ${given.map { it.get() }}")
                    return
                }
                Thread.onSpinWait()
            }
            error("a chunk was never given back: ${given.map { it.get() }}")
        }
    }

    private fun file(bytes: Int): FilePath {
        val p = Files.createTempFile("read-ahead-buffers", ".bin")
        p.toFile().deleteOnExit()
        Files.write(p, ByteArray(bytes) { (it % 251).toByte() })
        return FilePath.of(p.toString()).fold({ it }, { error("$it") })
    }

    private fun pos(at: Long): FilePosition = FilePosition.endOf(at.bytes)

    private suspend fun ReadScope.take(
        at: Long,
        memory: BufferFactory,
    ): Outcome<Int, Failure> {
        val got = readChunk(pos(at), 4096, memory).fold({ it }, { return Outcome.failed(it) })
        val n = got.remaining()
        got.freeIfNeeded()
        return Outcome.ok(n)
    }

    private fun ReadScope.seam(): JvmReadScope.AheadSeam = ((this as BlockReads).file as JvmReadScope).seam

    @Test
    fun aChunkTakenAndOneNotAskedForGoBackOnce() =
        runBlocking {
            val memory = Tracking()
            fs
                .read(file(1 shl 20)) {
                    repeat(6) { take(it * 4096L, memory).fold({ }, { error("$it") }) }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            memory.assertAllBackOnce()
        }

    @Test
    fun aReadElsewhereDropsTheChunkReadAhead() =
        runBlocking {
            val memory = Tracking()
            fs
                .read(file(1 shl 20)) {
                    take(0, memory).fold({ }, { error("$it") })
                    take(4096, memory).fold({ }, { error("$it") })
                    // The read ahead is for 8192; this read is elsewhere and gets its own bytes, not the failure or the chunk.
                    take(600_000, memory).fold({ assertEquals(4096, it) }, { error("$it") })
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            memory.assertAllBackOnce()
        }

    @Test
    fun closingWithAReadAheadPendingGivesItBack() =
        runBlocking {
            val memory = Tracking()
            fs
                .read(file(1 shl 20)) {
                    take(0, memory).fold({ }, { error("$it") })
                    take(4096, memory).fold({ }, { error("$it") })
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            memory.assertAllBackOnce()
        }

    @Test
    fun aFailedReadAheadGoesToTheNextReadInOrderAndNoOtherAndNobodyAfterClose() =
        runBlocking {
            val uncaught = AtomicInteger()
            val before = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> uncaught.incrementAndGet() }
            try {
                val memory = Tracking()
                fs
                    .read(file(1 shl 20)) {
                        seam().fault.set(FileFailure.Os(com.ditchoom.io.OsCode(5)))
                        take(0, memory).fold({ }, { error("$it") })
                        take(4096, memory).fold({ }, { error("$it") })
                        // The next read in order meets the failure, with its reason.
                        val failed = take(8192, memory).fold({ error("the failed read ahead answered bytes") }, { it })
                        assertTrue(
                            failed is FileFailure.Os && failed.code == com.ditchoom.io.OsCode(5),
                            "the reason is the read ahead's: $failed",
                        )
                        // It is told once: the read after it is a read of its own, and it starts the next read ahead, which fails.
                        seam().fault.set(FileFailure.Os(com.ditchoom.io.OsCode(6)))
                        take(8192, memory).fold({ assertEquals(4096, it) }, { error("the failure was told twice: $it") })
                        // Nobody asks for that failed read ahead: a read elsewhere drops it without a word.
                        take(900_000, memory).fold({ assertEquals(4096, it) }, { error("a read elsewhere met a failure: $it") })
                        seam().fault.set(FileFailure.Os(com.ditchoom.io.OsCode(7)))
                        take(0, memory).fold({ }, { error("$it") })
                        take(4096, memory).fold({ }, { error("$it") })
                        Outcome.Ok // closes with a failed read ahead pending
                    }.fold({ }, { error("$it") })
                memory.assertAllBackOnce()
                assertEquals(0, uncaught.get(), "nothing is reported as unhandled")
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(before)
            }
        }

    @Test
    fun aReaderCancelledWhileItWaitsForTheChunkLeavesNothingBehind() =
        runBlocking {
            val memory = Tracking()
            val held = CountDownLatch(1)
            val waiting = CompletableDeferred<Unit>()
            fs
                .read(file(1 shl 20)) {
                    seam().before.set { held.await() }
                    take(0, memory).fold({ }, { error("$it") })
                    take(4096, memory).fold({ }, { error("$it") }) // the read ahead for 8192 is held on the lane
                    val reader =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            waiting.complete(Unit)
                            take(8192, memory)
                        }
                    waiting.await()
                    reader.cancelAndJoin()
                    held.countDown()
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            memory.assertAllBackOnce()
        }

    @Test
    fun theEndOfTheFileIsTheEnd() =
        runBlocking {
            val memory = Tracking()
            fs
                .read(file(8192)) {
                    take(0, memory).fold({ }, { error("$it") })
                    take(4096, memory).fold({ }, { error("$it") })
                    val end = take(8192, memory).fold({ error("bytes past the end") }, { it })
                    assertTrue(end === End.PeerFinished)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            memory.assertAllBackOnce()
        }
}
