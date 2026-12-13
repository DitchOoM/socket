package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.OsCode
import com.ditchoom.io.copy
import com.ditchoom.io.send
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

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
            val file = fs.openWrite(path("/f")).fold({ it }, { error("$it") })
            file.write(FilePosition.Start, "0123456".toReadBuffer()).fold({ }, { error("$it") })
            val why = file.write(FilePosition.Start + 7.bytes, "789abcdef".toReadBuffer()).fold({ error("it fit") }, { it })
            assertEquals(3.bytes, assertIs<FileFailure.NoSpace>(why).written)
            assertIs<com.ditchoom.outcome.Unavailable>(why)
            assertEquals("0123456789", fake.text("/f"), "the bytes that fit are stored")
            fake.capacity = Extent.Bytes(100.bytes)
            file.write(FilePosition.Start + 10.bytes, "abcdef".toReadBuffer()).fold({ }, { error("$it") })
            assertEquals("0123456789abcdef", fake.text("/f"), "freeing space lets the same file go on from where it stopped")
        }

    @Test
    fun aSinkOfAFullVolumeFailsTheCopyWithNoSpace() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/src", "x".repeat(1000))
            fake.capacity = Extent.Bytes(2500.bytes)
            val why =
                fs
                    .read(path("/src")) {
                        fs.write(path("/dst"), Create.New) { to ->
                            // The second copy of 1000 bytes is the one that does not fit.
                            copy(reader(), to.writer()).fold({ }, { error("the first fits: $it") })
                            copy(reader(), to.writer(FilePosition.Start + 1000.bytes)).fold({ error("it fit") }, { it })
                        }
                    }
                    .fold({ it }, { error("$it") })
            assertIs<FileFailure.NoSpace>(why)
        }

    @Test
    fun theDescriptorTableFillsAtTheLimitAndFreesOnClose() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/a", "a")
            fake.descriptorLimit = 2
            val one = fs.openRead(path("/a")).fold({ it }, { error("$it") })
            val two = fs.openRead(path("/a")).fold({ it }, { error("$it") })
            assertEquals(2, fake.openHandles)
            val why = assertIs<FileFailure.OutOfDescriptors>(fs.openRead(path("/a")).fold({ error("a third opened") }, { it }))
            assertIs<com.ditchoom.outcome.Unavailable>(why)
            one.close()
            one.close()
            assertEquals(1, fake.openHandles)
            fs.openRead(path("/a")).fold({ it.close() }, { error("a freed descriptor opens: $it") })
            two.close()
            assertEquals(0, fake.openHandles)
        }

    @Test
    fun shortReadsReturnFewerBytesAndTheReaderStillDeliversEveryOne() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/a", "0123456789")
            fake.shortReads = 3
            val file = fs.openRead(path("/a")).fold({ it }, { error("$it") })
            val into = BufferFactory.Default.allocate(10.bytes)
            assertEquals(3, file.read(FilePosition.Start, into).fold({ it.count }, { error("$it") }))
            val out =
                com.ditchoom.io.testkit
                    .MemoryByteOut()
            assertEquals(10.bytes, copy(file.reader(), out).fold({ it }, { error("$it") }))
            assertEquals("0123456789", out.text)
        }

    @Test
    fun slowCallsWaitOnTheSchedulerAndSoRunInVirtualTime() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/a", "abc")
            fake.slow = 200.milliseconds
            val started = testScheduler.currentTime
            val file = fs.openRead(path("/a")).fold({ it }, { error("$it") })
            file.size().fold({ }, { error("$it") })
            assertEquals(400L, testScheduler.currentTime - started, "each call waited 200 ms of virtual time, and the test took none")
            file.close()
        }

    @Test
    fun aScriptedFailureTakesTheNextCallsOfOneKindOnly() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/a", "abc")
            fake.failNext(FileCall.OpenRead, FileFailure.AccessDenied(path("/a")), times = 2)
            repeat(2) { assertIs<FileFailure.AccessDenied>(fs.openRead(path("/a")).fold({ error("opened") }, { it })) }
            fs.openRead(path("/a")).fold({ it.close() }, { error("the third call is not scripted: $it") })
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            val file = fs.openWrite(path("/a")).fold({ it }, { error("$it") })
            assertEquals(OsCode(5), assertIs<FileFailure.Os>(file.sync(Durability.Flushed).fold({ error("synced") }, { it })).code)
            file.sync(Durability.Flushed).fold({ }, { error("$it") })
        }

    @Test
    fun aReadOnlyVolumeRefusesEveryChange() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put("/a", "abc")
            fake.readOnly = true
            assertSame(FileFailure.ReadOnlyVolume, fs.openWrite(path("/a")).fold({ error("opened") }, { it }))
            assertSame(FileFailure.ReadOnlyVolume, fs.delete(path("/a")).fold({ error("deleted") }, { it }))
            assertSame(FileFailure.ReadOnlyVolume, fs.createDirectories(path("/d")).fold({ error("made") }, { it }))
            fs.read(path("/a")) { }.fold({ }, { error("reading is allowed: $it") })
            assertEquals("abc", fake.text("/a"))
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
                    sync(Durability.Flushed).fold({ }, { error("$it") })
                }.fold({ }, { error("$it") })
            assertEquals(listOf(Durability.Ordered, Durability.Flushed), fake.syncs.map { it.durability })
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
                    val why = out.send("toolong".toReadBuffer()).fold({ error("sent") }, { it })
                    assertEquals(4.bytes, assertIs<FileFailure.NoSpace>(why).written)
                }.fold({ }, { error("$it") })
        }
}
