package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.Extent
import com.ditchoom.io.OsCode
import com.ditchoom.io.copy
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.UserAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The faults a test can script into the in-memory file system, each ending in the failure a real one would. */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeFileSystemFaultTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    @Test
    fun theVolumeFillsAtByteNAndTheWriteSaysHowFarItGot() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.capacity = Extent.Bytes(10.bytes)
            fs
                .write(path("/f")) {
                    write(FilePosition.Start, "0123456".toReadBuffer()).fold({ }, { error("$it") })
                    val why = write(FilePosition.Start + 7.bytes, "789abcdef".toReadBuffer()).fold({ error("it fit") }, { it })
                    assertEquals(3.bytes, assertIs<FileFailure.NoSpace>(why).written)
                    assertEquals<FailureKind>(FailureKind.needsUser(UserAction.FreeSpace), why.kind)
                    assertEquals("0123456789", fake.text(path("/f")), "the bytes that fit are stored")
                    fake.capacity = Extent.Bytes(100.bytes)
                    write(FilePosition.Start + 10.bytes, "abcdef".toReadBuffer()).fold({ }, { error("$it") })
                    assertEquals("0123456789abcdef", fake.text(path("/f")), "freeing space lets the same file go on from where it stopped")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aSinkOfAFullVolumeFailsTheCopyWithNoSpace() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/src"), "x".repeat(1000))
            fake.capacity = Extent.Bytes(2500.bytes)
            val why =
                fs
                    .read(path("/src")) {
                        fs.write(path("/dst"), Create.New) {
                            // The second copy of 1000 bytes is the one that does not fit.
                            copy(this@read.reader(), writer()).fold({ }, { error("the first fits: $it") })
                            val rest = this@read.reader()
                            val failed = copy(rest, writer(FilePosition.Start + 1000.bytes)).fold({ error("it fit") }, { it })
                            // What the failed send left of the chunk is the reader's: read it out, or its memory is never given back
                            // (wasm's linear memory is not garbage collected).
                            rest.readEach { readString() }
                            Outcome.ok(failed)
                        }
                    }.fold({ it }, { error("$it") })
            assertIs<FileFailure.NoSpace>(causeOf(why))
        }

    @Test
    fun theDescriptorTableFillsAtTheLimitAndFreesOnClose() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "a")
            fake.descriptorLimit = 2
            fs
                .read(path("/a")) {
                    fs
                        .read(path("/a")) {
                            assertEquals(2, fake.openHandles)
                            val why =
                                assertIs<FileFailure.OutOfDescriptors>(
                                    fs.read(path("/a")) { Outcome.Ok }.fold({ error("a third opened") }, { it }),
                                )
                            assertEquals<FailureKind>(FailureKind.busy, why.kind)
                            Outcome.Ok
                        }.fold({ }, { error("$it") })
                    assertEquals(1, fake.openHandles, "the inner block closed its file")
                    fs.read(path("/a")) { Outcome.Ok }.fold({ }, { error("a freed descriptor opens: $it") })
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun shortReadsReturnFewerBytesAndTheReaderStillDeliversEveryOne() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "0123456789")
            fake.shortReads = 3
            val out =
                com.ditchoom.io.testkit
                    .MemoryByteOut()
            fs
                .read(path("/a")) {
                    val into = BufferFactory.Default.allocate(10.bytes)
                    assertEquals(3, read(FilePosition.Start, into).fold({ it.count }, { error("$it") }))
                    assertEquals(10.bytes, copy(reader(), out).fold({ it }, { error("$it") }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("0123456789", out.text)
        }

    @Test
    fun slowCallsWaitOnTheSchedulerAndSoRunInVirtualTime() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "abc")
            fake.slow = 200.milliseconds
            val started = testScheduler.currentTime
            fs
                .read(path("/a")) {
                    size().fold({ }, { error("$it") })
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(
                400L,
                testScheduler.currentTime - started,
                "the open and the size each waited 200 ms of virtual time, and the test took none",
            )
        }

    @Test
    fun aScriptedFailureTakesTheNextCallsOfOneKindOnly() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "abc")
            fake.failNext(FileCall.OpenRead, FileFailure.AccessDenied(path("/a")), times = 2)
            repeat(2) { assertIs<FileFailure.AccessDenied>(fs.read(path("/a")) { Outcome.Ok }.fold({ error("opened") }, { it })) }
            fs.read(path("/a")) { Outcome.Ok }.fold({ }, { error("the third call is not scripted: $it") })
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            val why = fs.write(path("/a")) { sync(Durability.OnDisk) }.fold({ error("synced") }, { it })
            assertEquals(OsCode(5), assertIs<FileFailure.Os>(assertIs<FileFailure.SyncFailed>(why).why).code)
        }

    @Test
    fun afterAFailedSyncAFileTakesNothingMoreAndANewOpenDoes() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            fs
                .append(path("/log")) {
                    val first = append("a".toReadBuffer(), Durability.Ordered).fold({ error("synced") }, { it })
                    assertIs<FileFailure.SyncFailed>(first.ofAppend(at = 0L, stored = 1))
                    assertIs<FileFailure.SyncFailed>(append(listOf("b".toReadBuffer())).fold({ error("appended") }, { it }))
                    assertIs<FileFailure.SyncFailed>(sync(Durability.OnDisk).fold({ error("synced") }, { it }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("a", fake.text(path("/log")))
            fs.append(path("/log")) { append("c".toReadBuffer(), Durability.Ordered) }.fold({ }, { error("$it") })
        }

    @Test
    fun aGatherThatDoesNotFitSaysHowMuchOfTheWholeCallWasStored() =
        runTest {
            val fake = FakeFileSystem()
            fake.capacity = Extent.Bytes(5.bytes)
            val why =
                fake.system
                    .append(path("/log")) { append(listOf("abc".toReadBuffer(), "def".toReadBuffer(), "ghi".toReadBuffer())) }
                    .fold({ error("appended") }, { it })
            assertEquals(5.bytes, assertIs<FileFailure.NoSpace>(why.ofAppend(at = 0L, stored = 5)).written)
            assertEquals("abcde", fake.text(path("/log")))
        }

    @Test
    fun aReadOnlyVolumeRefusesEveryChange() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "abc")
            fake.readOnly = true
            assertSame(FileFailure.ReadOnlyVolume, fs.write(path("/a")) { Outcome.Ok }.fold({ error("opened") }, { it }))
            assertSame(FileFailure.ReadOnlyVolume, fs.delete(path("/a")).fold({ error("deleted") }, { it }))
            assertSame(FileFailure.ReadOnlyVolume, fs.createDirectories(path("/d")).fold({ error("made") }, { it }))
            fs.read(path("/a")) { Outcome.Ok }.fold({ }, { error("reading is allowed: $it") })
            assertEquals("abc", fake.text(path("/a")))
        }

    @Test
    fun theSyncsAskedForAreRecordedInOrder() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fs
                .append(path("/log")) {
                    append("a".toReadBuffer(), Durability.Ordered).fold({ }, { error("$it") })
                    append("b".toReadBuffer()).fold({ }, { error("$it") })
                    sync(Durability.OnDisk)
                }.fold({ }, { error("$it") })
            assertEquals(listOf(Durability.Ordered, Durability.OnDisk), fake.syncs.map { it.durability })
        }

    @Test
    fun aSendToAFileWriterOfAFullVolumeIsTheSameTypedFailure() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.capacity = Extent.Bytes(4.bytes)
            fs
                .write(path("/f")) {
                    val out = writer()
                    val why = out.write("toolong".toReadBuffer()).fold({ error("sent") }, { it })
                    assertEquals(4.bytes, assertIs<FileFailure.NoSpace>(causeOf(why)).written)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aFileCutWhileItIsReadEndsTheStreamAtTheNewEnd() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "0123456789")
            val out =
                com.ditchoom.io.testkit
                    .MemoryByteOut()
            fs
                .read(path("/a")) {
                    val into = BufferFactory.Default.allocate(4.bytes)
                    assertEquals(4, read(FilePosition.Start, into).fold({ it.count }, { error("$it") }))
                    fs.write(path("/a")) { truncate(6.bytes) }.fold({ }, { error("$it") })
                    // 4 bytes were read before the cut; the stream from there finds only the 2 that remain.
                    assertEquals(2.bytes, copy(reader(from = FilePosition.Start + 4.bytes), out).fold({ it }, { error("$it") }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("45", out.text)
        }

    /** More than the first chunk of a stream, which is what fits one read. */
    private val long = "0123456789".repeat(20_000)

    private suspend fun FakeFileSystem.streamed(meanwhile: suspend (chunk: Int) -> Unit): Pair<Int, End> =
        system
            .read(path("/a")) {
                var got = 0
                var chunk = 0
                val end =
                    reader().readEach {
                        got += readString().length
                        meanwhile(++chunk)
                    }
                Outcome.ok(got to end)
            }.fold({ it }, { error("$it") })

    @Test
    fun aStreamOverAFileThatIsCutDoesNotEndAsOneThatWasReadToItsEnd() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), long)

            suspend fun cutTo(size: Int) = fake.system.write(path("/a")) { truncate(size.bytes) }.fold({ }, { error("$it") })
            // Behind what was read, and in front of it.
            for (size in listOf(1_000, 197_000)) {
                fake.put(path("/a"), long)
                val (got, end) = fake.streamed { chunk -> if (chunk == 2) cutTo(size) }
                assertEquals(FileLoss.CutShort, assertIs<End.Lost>(end).why)
                assertTrue(got < 200_000)
            }
            fake.put(path("/a"), long)
            assertEquals(200_000 to End.PeerFinished, fake.streamed { })
            // One that grows is streamed to its new end.
            val (more, end) =
                fake.streamed { chunk ->
                    if (chunk == 2) fake.system.append(path("/a")) { append("more".toReadBuffer()) }.fold({ }, { error("$it") })
                }
            assertEquals(200_004 to End.PeerFinished, more to end)
        }

    @Test
    fun aRangeThatGoesPastTheEndOfAFileEndsWithTheFile() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/a"), long)
            fake.system
                .read(path("/a")) {
                    for (size in listOf(199_990, 199_991, 500_000, Long.MAX_VALUE)) {
                        var got = 0
                        val end = reader(FilePosition.Start + 10.bytes, Extent.Bytes(size.bytes)).readEach { got += readString().length }
                        assertEquals(199_990 to End.PeerFinished, got to end)
                    }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    fun aReplaceMakesTheNameAsDurableAsTheBytesOrSaysThatItIsNot() =
        runTest {
            val fake = FakeFileSystem()
            fake.put(path("/dir/f"), "old")

            suspend fun replace(
                at: String,
                durability: Durability,
            ) = fake.system.replace(path(at), durability) { write(FilePosition.Start, "new".toReadBuffer()) }
            replace("/dir/f", Durability.InSystem).fold({ }, { error("$it") })
            assertEquals(emptyList(), fake.syncs)
            replace("/dir/f", Durability.Ordered).fold({ }, { error("$it") })
            assertEquals(listOf("/dir/f.replacing Ordered", "/dir Ordered"), fake.syncs.map { "${it.path} ${it.durability}" })
            replace("f", Durability.OnDisk).fold({ }, { error("$it") })
            assertEquals(". OnDisk", fake.syncs.last().let { "${it.path} ${it.durability}" })
            fake.put(path("/dir/f"), "old")
            fake.failNext(FileCall.SyncDirectory, FileFailure.Unsupported(FileFeature.DirectorySync))
            val why = assertIs<FileFailure.NameNotDurable>(replace("/dir/f", Durability.Ordered).fold({ error("durable") }, { it }))
            assertEquals("/dir/f", why.path.text)
            assertEquals(FileFeature.DirectorySync, assertIs<FileFailure.Unsupported>(why.why).what)
            assertEquals("new", fake.text(path("/dir/f")))
        }

    @Test
    fun aFailureToCloseIsToldWhereTheBlockHadNoneAndAReplaceThenLeavesTheOldFile() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            val io = FileFailure.Os(OsCode(5))
            fake.put(path("/f"), "old")
            fake.failNext(FileCall.Close, io)
            assertSame(io, fs.write(path("/f")) { Outcome.Ok }.fold({ error("closed") }, { it }))
            fake.failNext(FileCall.Close, io)
            assertSame(io, fs.append(path("/f")) { Outcome.Ok }.fold({ error("closed") }, { it }))
            fake.failNext(FileCall.Close, io)
            assertSame(io, fs.replace(path("/f"), Durability.InSystem) { Outcome.Ok }.fold({ error("closed") }, { it }))
            assertEquals("old", fake.text(path("/f")))
            assertEquals(listOf(path("/f")), fake.files())
            fake.failNext(FileCall.Close, io)
            val own: Outcome<Unit, Failure> = fs.write(path("/f")) { Outcome.failed(FileFailure.Busy) }
            assertSame(FileFailure.Busy, own.fold({ error("the block failed") }, { it }))
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun aCallCancelledInTheMiddleLeavesNoHandleOpen() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/a"), "abc")
            fake.slow = 1.seconds
            val reading =
                launch {
                    fs.read(path("/a")) {
                        size().fold({ }, { error("$it") })
                        Outcome.Ok
                    }
                }
            // The open took its second; the size is waiting on the next one.
            testScheduler.advanceTimeBy(1_500)
            testScheduler.runCurrent()
            assertEquals(1, fake.openHandles)
            reading.cancelAndJoin()
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun aVolumeThatDoesNotKeepTheLevelFailsEveryCallThatAsksForItWithWhatItReached() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.keeps = Durability.InSystem
            fake.put(path("/f"), "old")

            fun Outcome<*, *>.refused() =
                assertEquals(Durability.InSystem, assertIs<FileFailure.NotDurable>(fold({ error("claimed: $it") }, { it })).reached)
            fs
                .append(path("/f")) {
                    sync(Durability.OnDisk).refused()
                    sync(Durability.InSystem).fold({ }, { error("$it") })
                    append("a".toReadBuffer(), Durability.Ordered)
                        .fold<Outcome<Unit, Failure>>({ error("claimed: $it") }, { Outcome.failed(it.ofAppend(at = 3L, stored = 1)) })
                        .refused()
                    assertEquals(4L, append("b".toReadBuffer()).fold({ it.fromStart }, { error("the file goes on: $it") }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            fs.replace(path("/f"), Durability.OnDisk) { write(FilePosition.Start, "new".toReadBuffer()) }.refused()
            fs.write(path("/f")) { sync(Durability.Ordered) }.refused()
            fs.syncDirectory(path("/"), Durability.Ordered).refused()
            assertEquals("oldab", fake.text(path("/f")))
        }

    /** A file's error ends the stream as [com.ditchoom.outcome.End.Lost], with the file's failure as its cause. */
    private fun causeOf(why: com.ditchoom.outcome.Failure): com.ditchoom.outcome.Failure =
        (assertIs<com.ditchoom.outcome.End.Lost>(why).cause as com.ditchoom.outcome.LossCause.Failed).failure
}
