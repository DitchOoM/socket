@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a link over a file does that a link over a socket does not: it has only the directions its handle was opened for. */
class FileLinkTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private class Report :
        LinkReads,
        LinkWrites {
        var bytes = -1
        var finished = false
        var written = false
        var end: End? = null

        override fun bytes(count: Int) {
            bytes = count
        }

        override fun finished() {
            finished = true
        }

        override fun written() {
            written = true
        }

        override fun ended(end: End) {
            this.end = end
        }
    }

    @Test
    fun aLinkOverAReadFileHasNoSendDirection() =
        runTest {
            val fs = FakeFileSystem()
            fs.put("/a", "data")
            val file = fs.openRead(path("/a")).fold({ it }, { error("$it") })
            val link = file.link()
            val sent = Report()
            link.write(listOf("x".toReadBuffer()), sent)
            assertIs<End.WeClosed>(sent.end)
            val finish = Report()
            link.finish(finish)
            assertTrue(finish.written, "ending a direction that never opened has nothing to end")
            link.close()
            fs.read(path("/a")) { }.fold({ }, { error("a link that does not own the file leaves it open: $it") })
            assertEquals(1, fs.openHandles)
            file.close()
        }

    @Test
    fun aLinkOverAnAppendFileHasNothingToReadAndSyncsWhenItFinishes() =
        runTest {
            val fs = FakeFileSystem()
            val log = fs.openAppend(path("/log")).fold({ it }, { error("$it") })
            val link = log.link(Durability.Ordered, closesFile = true)
            val read = Report()
            link.read(BufferFactory.Default.allocate(8.bytes), read)
            assertTrue(read.finished)
            val wrote = Report()
            link.write(listOf("a".toReadBuffer(), "b".toReadBuffer()), wrote)
            assertTrue(wrote.written)
            assertEquals(emptyList(), fs.syncs, "nothing is synced before the link finishes")
            link.finish(Report())
            assertEquals(listOf(Durability.Ordered), fs.syncs.map { it.durability })
            link.close()
            assertEquals("ab", fs.text("/log"))
            assertEquals(0, fs.openHandles, "a link that owns the file closes it")
        }

    @Test
    fun aFailedWriteEndsTheLinkAsLostWithAFileKind() =
        runTest {
            val fs = FakeFileSystem()
            fs.capacity = 2.bytes
            val file = fs.openWrite(path("/f")).fold({ it }, { error("$it") })
            val link = file.link(writeAt = FilePosition.Start)
            val report = Report()
            link.write(listOf("toolong".toReadBuffer()), report)
            assertEquals(FileLoss.WriteFailed, assertIs<End.Lost>(report.end).why)
            link.close()
        }

    @Test
    fun aFailedReadEndsTheLinkAsLostWithAFileKind() =
        runTest {
            val fs = FakeFileSystem()
            fs.put("/a", "abc")
            fs.failNext(FileCall.Read, FileFailure.Os(com.ditchoom.io.OsCode(5)))
            val link = fs.openRead(path("/a")).fold({ it }, { error("$it") }).link(closesFile = true)
            val report = Report()
            link.read(BufferFactory.Default.allocate(8.bytes), report)
            assertEquals(FileLoss.ReadFailed, assertIs<End.Lost>(report.end).why)
            link.abort(EndCode.None)
            assertEquals(0, fs.openHandles)
        }

    @Test
    fun theLinkReadsOnlyItsLengthAndFinishesThere() =
        runTest {
            val fs = FakeFileSystem()
            fs.put("/a", "0123456789")
            val link =
                fs
                    .openRead(path("/a"))
                    .fold({
                        it
                    }, { error("$it") })
                    .link(from = FilePosition.Start + 2.bytes, length = 4.bytes, closesFile = true)
            val into = BufferFactory.Default.allocate(64.bytes)
            val first = Report()
            link.read(into, first)
            assertEquals(4, first.bytes, "the room was 64 bytes and the range 4")
            assertEquals(4, into.position())
            val second = Report()
            link.read(into, second)
            assertTrue(second.finished)
            link.close()
        }
}
