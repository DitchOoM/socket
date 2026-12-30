@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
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
            val fake = FakeFileSystem()
            fake.put(path("/a"), "data")
            val file = fake.openRead(path("/a")).fold({ it }, { error("$it") })
            val link = file.link()
            val sent = Report()
            link.writeAll(listOf("x".toReadBuffer()), sent)
            assertIs<End.WeClosed>(sent.end)
            val finish = Report()
            link.finish(finish)
            assertTrue(finish.written, "ending a direction that never opened has nothing to end")
            link.close()
            assertEquals(1, fake.openHandles, "a link does not close the file: its scope does")
            file.close()
        }

    @Test
    fun aLinkOverAnAppendFileHasNothingToReadAndSyncsWhenItFinishes() =
        runTest {
            val fake = FakeFileSystem()
            val log = fake.openAppend(path("/log")).fold({ it }, { error("$it") })
            val link = log.link(Durability.Ordered)
            val read = Report()
            link.read(BufferFactory.Default.allocate(8.bytes), read)
            assertTrue(read.finished)
            val wrote = Report()
            link.writeAll(listOf("a".toReadBuffer(), "b".toReadBuffer()), wrote)
            assertTrue(wrote.written)
            assertEquals(emptyList(), fake.syncs, "nothing is synced before the link finishes")
            link.finish(Report())
            assertEquals(listOf(Durability.Ordered), fake.syncs.map { it.durability })
            link.close()
            assertEquals("ab", fake.text(path("/log")))
            assertEquals(1, fake.openHandles, "the link leaves the file to its scope")
            log.close()
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun aFailedWriteEndsTheLinkAsLostWithAFileKind() =
        runTest {
            val fake = FakeFileSystem()
            fake.capacity = Extent.Bytes(2.bytes)
            val file = fake.openWrite(path("/f")).fold({ it }, { error("$it") })
            val link = file.link(writeAt = FilePosition.Start)
            val report = Report()
            link.writeAll(listOf("toolong".toReadBuffer()), report)
            val end = assertIs<End.Lost>(report.end)
            assertEquals(FileLoss.WriteFailed, end.why)
            assertEquals(2.bytes, assertIs<FileFailure.NoSpace>(assertIs<LossCause.Failed>(end.cause).failure).written)
            link.close()
        }

    @Test
    fun aFailedReadEndsTheLinkAsLostWithAFileKind() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), "abc")
            val why = FileFailure.Os(com.ditchoom.io.OsCode(5))
            fake.failNext(FileCall.Read, why)
            val link = fake.openRead(path("/a")).fold({ it }, { error("$it") }).link()
            val report = Report()
            link.read(BufferFactory.Default.allocate(8.bytes), report)
            val end = assertIs<End.Lost>(report.end)
            assertEquals(FileLoss.ReadFailed, end.why)
            assertSame(why, assertIs<LossCause.Failed>(end.cause).failure)
            link.abort(EndCode.None)
        }

    @Test
    fun aSyncThatFailsAtTheLinksFinishIsTheCauseOfItsEnd() =
        runTest {
            val fake = FakeFileSystem()
            fake.keeps = Durability.InSystem
            val log = fake.openAppend(path("/log")).fold({ it }, { error("$it") })
            val report = Report()
            log.link(Durability.OnDisk).finish(report)
            val why = assertIs<LossCause.Failed>(assertIs<End.Lost>(report.end).cause).failure
            assertEquals(Durability.InSystem, assertIs<FileFailure.NotDurable>(why).reached)
            log.close().fold({ }, { error("$it") })
        }

    @Test
    fun aReadLoopOverAFileThatFailsSaysWhyAndNotThatItWaited() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), "abc")
            val why = FileFailure.Os(com.ditchoom.io.OsCode(5))
            fake.failNext(FileCall.Read, why)
            fake.system
                .read(path("/a")) {
                    val end = assertIs<End.Lost>(reader().readEach { skip() })
                    assertNotEquals(LossKind.IdleTimeout, end.why)
                    assertSame(why, assertIs<LossCause.Failed>(end.cause).failure)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun theLinkReadsOnlyItsLengthAndFinishesThere() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), "0123456789")
            val link =
                fake
                    .openRead(path("/a"))
                    .fold({
                        it
                    }, { error("$it") })
                    .link(from = FilePosition.Start + 2.bytes, extent = Extent.Bytes(4.bytes))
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

    @Test
    fun aLinkKeptPastItsScopesBlockEndsAsWeClosed() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "0123456789")
            var link: ByteLink? = null
            fs.read(path("/a")) { Outcome.ok(link()).also { link = it.fold({ made -> made }, { null }) } }.fold({ }, { error("$it") })
            val kept = link ?: error("the block ran")
            val report = Report()
            kept.read(BufferFactory.Default.allocate(8.bytes), report)
            assertIs<End.WeClosed>(report.end)
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun aFileCutWhileTheLinkReadsItIsNotAPeerThatFinished() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), "0123456789")
            val file = fake.openWrite(path("/a")).fold({ it }, { error("$it") })
            for (size in listOf(10, 6, 2)) {
                file.truncate(0.bytes).fold({ }, { error("$it") })
                file.truncate(10.bytes).fold({ }, { error("$it") })
                val link = file.link(writeAt = FilePosition.Start)
                val into = BufferFactory.Default.allocate(4.bytes)

                suspend fun read(): Report {
                    into.position(0)
                    into.setLimit(4)
                    return Report().also { link.read(into, it) }
                }
                assertEquals(listOf(4, 4), listOf(read().bytes, read().bytes))
                file.truncate(size.bytes).fold({ }, { error("$it") })
                if (size == 10) assertEquals(2, read().bytes)
                val last = read()
                assertEquals(size == 10, last.finished)
                if (size < 10) assertEquals(FileLoss.CutShort, assertIs<End.Lost>(last.end).why)
            }
            file.close().fold({ }, { error("$it") })
        }
}
