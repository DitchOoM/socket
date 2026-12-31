package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What is in memory is read where it is asked for; what is not goes to the lane, and the caller sees one read. */
class CacheFirstTests {
    /** Answers each read with the next of [answers], a count with as many `c`. */
    private class Scripted(
        answers: List<FromCache>,
    ) : CachedReads {
        private val left = ArrayDeque(answers)
        val places = ArrayList<Long>()

        override fun read(
            at: Long,
            into: WriteBuffer,
        ): FromCache {
            places += at
            val answer = left.removeFirst()
            repeat(answer.count) { into.writeByte('c'.code.toByte()) }
            return answer
        }
    }

    /** The lane, which counts what it is asked. */
    private class Drive(
        private val answer: () -> Outcome<ReadAt, FileNotRead>,
    ) : Reads {
        var asked = 0

        override suspend fun read(
            at: FilePosition,
            into: WriteBuffer,
        ): Outcome<ReadAt, FileNotRead> {
            asked++
            return answer()
        }
    }

    private val room get() = BufferFactory.managed().allocate(8.bytes)

    /** A file of ten digits, read on [lane]. */
    private fun digits(lane: FileLane) =
        Reads { at, into ->
            lane
                .run {
                    val text = "0123456789".drop(at.fromStart.toInt()).take(into.remaining())
                    text.forEach { into.writeByte(it.code.toByte()) }
                    Outcome.ok(if (text.isEmpty()) ReadAt.End else ReadAt.got(text.length))
                }.asFileNotRead()
        }

    private val refused = Reads { _, _ -> error("the lane was asked") }

    @Test
    fun whatIsInMemoryNeedsNoLaneAndTheEndIsTheLanesToTell() =
        runTest {
            val lane = Drive { Outcome.ok(ReadAt.End) }
            val reads = CacheFirst(Scripted(listOf(FromCache.got(8), FromCache.got(2), FromCache.NoBytes, FromCache.NoBytes)), lane, 8)
            assertEquals(8, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") }))
            assertEquals(
                2,
                reads.read(FilePosition.Start + 8.bytes, room).fold({
                    it.count
                }, { error("$it") }),
                "no bytes behind bytes is a short read",
            )
            assertEquals(0, lane.asked, "the bytes needed no lane")
            assertTrue(reads.read(FilePosition.Start + 10.bytes, room).fold({ it.isEnd }, { error("$it") }))
            assertEquals(1, lane.asked, "one hop for the end")
        }

    /** What the cache says of ten digits, read to the end: whole, short, nothing (Linux 5.9 and 5.10 say nothing in the middle of a file) or not there. */
    private class Digits(
        private val script: List<Int>,
    ) : CachedReads {
        private var step = 0

        override fun read(
            at: Long,
            into: WriteBuffer,
        ): FromCache {
            val say = script[step++ % script.size]
            val text = "0123456789".drop(at.toInt())
            return when {
                say == 0 -> FromCache.NoBytes
                say < 0 -> FromCache.Missing
                else -> {
                    val n = minOf(say, text.length, into.remaining())
                    if (n == 0) return FromCache.NoBytes
                    text.take(n).forEach { into.writeByte(it.code.toByte()) }
                    FromCache.got(n)
                }
            }
        }
    }

    /** A cached read that answers 0 where the file goes on is no end: the whole file comes, and the lane alone says where it stops. */
    @Test
    fun aZeroInTheMiddleOrAShortReadIsNeverTheEnd() =
        runTest {
            for (script in listOf(listOf(0), listOf(3, 0), listOf(0, 2, 0, 5), listOf(1), listOf(4, -1, 0), listOf(100, 0, 100))) {
                // The lane's read: the bytes there are, and the end where the file ends.
                val plain =
                    Reads { at, into ->
                        val text = "0123456789".drop(at.fromStart.toInt()).take(into.remaining())
                        text.forEach { into.writeByte(it.code.toByte()) }
                        Outcome.ok(if (text.isEmpty()) ReadAt.End else ReadAt.got(text.length))
                    }
                val reads = CacheFirst(Digits(script), plain, 8)
                var at = 0
                val got = StringBuilder()
                while (true) {
                    val into = room
                    val answer = reads.read(FilePosition.Start + at.bytes, into).fold({ it }, { error("$it") })
                    if (answer.isEnd) break
                    into.resetForRead()
                    got.append(into.readText(answer.count))
                    at += answer.count
                }
                assertEquals("0123456789", got.toString(), "script $script")
            }
        }

    /** Such a read never suspends, so nothing else would tell a caller in a loop that it was cancelled. */
    @Test
    fun aCancelledCallerGetsNoMoreOfWhatIsInMemory() =
        runTest {
            val reads = CacheFirst(Scripted(listOf(FromCache.got(8), FromCache.got(8), FromCache.got(8))), refused, 8)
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
        }

    @Test
    fun whatIsNotInMemoryWaitsForTheLaneAndFollowsWhatWas() =
        runTest {
            for (cached in listOf(listOf(), listOf(3), listOf(1, 2))) {
                val asleep = HeldLane()
                val cache = Scripted(cached.map(FromCache::got) + FromCache.Missing)
                val into = room
                val read =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        CacheFirst(cache, digits(FileLane(asleep, 4)), 8).read(FilePosition.Start + 1.bytes, into)
                    }
                assertFalse(read.isCompleted, "it answered without the bytes that are not in memory")
                assertEquals(1, asleep.waiting)
                asleep.runAll()
                assertEquals(8, read.await().fold({ it.count }, { error("$it") }))
                into.resetForRead()
                assertEquals("c".repeat(cached.sum()) + "12345678".substring(cached.sum()), into.readText(8))
                assertEquals(1L + cached.sum(), cache.places.last(), "each asks where the last one ended")
            }
        }

    @Test
    fun aVolumeWithoutSuchReadsIsAskedOnce() =
        runTest {
            val drive = Drive { Outcome.ok(ReadAt.got(8)) }
            // A second question would find no answer left and throw.
            val reads = CacheFirst(Scripted(listOf(FromCache.Unsupported)), drive, 8)
            repeat(3) { assertEquals(8, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") })) }
            assertEquals(3, drive.asked)
        }

    @Test
    fun aLibraryThatIsNotThereIsAskedOnceToo() =
        runTest {
            val drive = Drive { Outcome.ok(ReadAt.got(8)) }
            val reads = CacheFirst(Scripted(listOf(FromCache.NoLibrary)), drive, 8)
            repeat(3) { assertEquals(8, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") })) }
            assertEquals(3, drive.asked)
        }

    /** A full buffer is not the end of the file: nobody is asked, in memory or on the lane. */
    @Test
    fun aBufferWithNoRoomLeftIsNoRoomAndAsksNobody() =
        runTest {
            val full = BufferFactory.managed().allocate(2.bytes).also { repeat(2) { _ -> it.writeByte(1) } }
            val answer = CacheFirst(Scripted(emptyList()), refused, 8).read(FilePosition.Start + 100.bytes, full)
            assertEquals(ReadAt.NoRoom, answer.fold({ it }, { error("$it") }))
        }

    @Test
    fun aLargeReadIsNotCopiedOnTheCallersThread() =
        runTest {
            val drive = Drive { Outcome.ok(ReadAt.got(8)) }
            assertEquals(8, CacheFirst(Scripted(emptyList()), drive, 7).read(FilePosition.Start, room).fold({ it.count }, { error("$it") }))
        }

    @Test
    fun aFailureBehindBytesThatCameIsTheNextReadsToMeet() =
        runTest {
            val broken = Reads { _, _ -> Outcome.failed(FileFailure.Os(OsCode(5))) }
            val reads =
                CacheFirst(
                    Scripted(listOf(FromCache.got(5), FromCache.Missing, FromCache.Missing, FromCache.got(5), FromCache.Closed)),
                    broken,
                    8,
                )
            assertEquals(5, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") }))
            assertEquals(FileFailure.Os(OsCode(5)), reads.read(FilePosition.Start + 5.bytes, room).fold({ error("read") }, { it }))
            assertEquals(5, reads.read(FilePosition.Start, room).fold({ it.count }, { error("$it") }), "closed behind bytes that came")
        }

    @Test
    fun aClosedFileIsNotReadOnTheLaneEither() =
        runTest {
            assertEquals(
                FileFailure.Closed,
                CacheFirst(Scripted(listOf(FromCache.Closed)), refused, 8).read(FilePosition.Start, room).fold({ error("read") }, { it }),
            )
        }
}
