@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Each call names the failures it can have: the failure of a family is read in a `when` with no `else`, which the compiler refuses to
 * compile when a case is added or taken away, and each case is made once through the in-memory file system. A case that a family lists and
 * that nothing can make, or that something makes and the family does not list, turns one of these red.
 */
class FileFailureNamesTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private val file = path("/f")
    private val dir = path("/d")

    private fun <F : Failure> Outcome<*, F>.why(): F = fold({ error("the call did not fail") }, { it })

    private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { error("$it") })

    private fun rig(): FakeFileSystem =
        FakeFileSystem().also {
            it.put(file, "0123456789")
            it.put(path("/d/inner"), "y")
        }

    private val noDescriptor = FileFailure.OutOfDescriptors(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(1)))

    /** The cases that no call of the family makes by itself in a fake, made by saying that the system answered them. */
    private val system: List<FileFailure> =
        listOf(
            FileFailure.AccessDenied(file),
            FileFailure.Busy,
            FileFailure.Unsupported(FileFeature.FileSystem),
            FileFailure.Os(OsCode(5)),
            FileFailure.PlatformSaid("the platform's words"),
        )

    /** What a call on an open file can be told by the system, which is every one of those but that there are no files at all. */
    private val handleSystem: List<FileFailure> = system.filterNot { it is FileFailure.Unsupported }

    // --- the names: no else, so a case that is added or taken away is a compile error here ---

    private fun name(why: FileNotOpened): String =
        when (why) {
            is FileFailure.NotFound -> "NotFound"
            is FileFailure.AlreadyExists -> "AlreadyExists"
            is FileFailure.AccessDenied -> "AccessDenied"
            is FileFailure.WrongKind -> "WrongKind"
            FileFailure.ReadOnlyVolume -> "ReadOnlyVolume"
            is FileFailure.NoSpace -> "NoSpace"
            is FileFailure.OutOfDescriptors -> "OutOfDescriptors"
            is FileFailure.Locked -> "Locked"
            FileFailure.Busy -> "Busy"
            is FileFailure.Unsupported -> "Unsupported"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: PathNotRead): String =
        when (why) {
            is FileFailure.NotFound -> "NotFound"
            is FileFailure.AccessDenied -> "AccessDenied"
            is FileFailure.WrongKind -> "WrongKind"
            is FileFailure.OutOfDescriptors -> "OutOfDescriptors"
            FileFailure.Busy -> "Busy"
            is FileFailure.Unsupported -> "Unsupported"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: PathNotChanged): String =
        when (why) {
            is FileFailure.NotFound -> "NotFound"
            is FileFailure.AlreadyExists -> "AlreadyExists"
            is FileFailure.AccessDenied -> "AccessDenied"
            is FileFailure.WrongKind -> "WrongKind"
            is FileFailure.NotEmpty -> "NotEmpty"
            is FileFailure.CrossDevice -> "CrossDevice"
            FileFailure.ReadOnlyVolume -> "ReadOnlyVolume"
            is FileFailure.NoSpace -> "NoSpace"
            FileFailure.Busy -> "Busy"
            is FileFailure.Unsupported -> "Unsupported"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: DirectoryNotSynced): String =
        when (why) {
            is FileFailure.NotFound -> "NotFound"
            is FileFailure.AccessDenied -> "AccessDenied"
            is FileFailure.WrongKind -> "WrongKind"
            is FileFailure.OutOfDescriptors -> "OutOfDescriptors"
            is FileFailure.SyncFailed -> "SyncFailed"
            is FileFailure.NotDurable -> "NotDurable"
            FileFailure.Busy -> "Busy"
            is FileFailure.Unsupported -> "Unsupported"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: FileNotRead): String =
        when (why) {
            is FileFailure.AccessDenied -> "AccessDenied"
            FileFailure.Closed -> "Closed"
            FileFailure.Busy -> "Busy"
            FileFailure.EndOfFile -> "EndOfFile"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: FileNotWritten): String =
        when (why) {
            is FileFailure.AccessDenied -> "AccessDenied"
            FileFailure.Closed -> "Closed"
            FileFailure.Busy -> "Busy"
            is FileFailure.NoSpace -> "NoSpace"
            FileFailure.ReadOnlyVolume -> "ReadOnlyVolume"
            is FileFailure.SyncFailed -> "SyncFailed"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: FileNotAppended): String =
        when (why) {
            is FileFailure.AccessDenied -> "AccessDenied"
            FileFailure.Closed -> "Closed"
            FileFailure.Busy -> "Busy"
            is FileFailure.NoSpace -> "NoSpace"
            FileFailure.ReadOnlyVolume -> "ReadOnlyVolume"
            is FileFailure.SyncFailed -> "SyncFailed"
            is FileFailure.AppendFailed -> "AppendFailed"
            is FileFailure.NotDurable -> "NotDurable"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: FileNotSynced): String =
        when (why) {
            FileFailure.Closed -> "Closed"
            FileFailure.Busy -> "Busy"
            is FileFailure.SyncFailed -> "SyncFailed"
            is FileFailure.NotDurable -> "NotDurable"
        }

    private fun name(why: FileNotClosed): String =
        when (why) {
            is FileFailure.NoSpace -> "NoSpace"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
        }

    private fun name(why: WholeFileNotRead): String =
        when (why) {
            is FileFailure.NotFound -> "NotFound"
            is FileFailure.AccessDenied -> "AccessDenied"
            is FileFailure.WrongKind -> "WrongKind"
            is FileFailure.OutOfDescriptors -> "OutOfDescriptors"
            FileFailure.Busy -> "Busy"
            is FileFailure.Unsupported -> "Unsupported"
            is FileFailure.Os -> "Os"
            is FileFailure.PlatformSaid -> "PlatformSaid"
            is FileFailure.LargerThanAsked -> "LargerThanAsked"
        }

    /** The root names every case there is, those that no call of a family makes (a replace's leftovers) included. */
    private fun name(why: FileFailure): String =
        when (why) {
            is FileNotOpened, is PathNotRead, is PathNotChanged, is DirectoryNotSynced -> "a case of a call"
            is FileNotRead, is FileNotWritten, is FileNotAppended, is FileNotSynced -> "a case of a call"
            is FileNotClosed, is WholeFileNotRead -> "a case of a call"
            is FileFailure.NewFileLeftBehind -> "NewFileLeftBehind"
            is FileFailure.NameNotDurable -> "NameNotDurable"
        }

    @Test
    fun theFailuresOfAReplaceAreCasesOfNoCall() {
        assertEquals("NewFileLeftBehind", name(FileFailure.NewFileLeftBehind(file, FileFailure.Busy, FileFailure.Busy) as FileFailure))
        assertEquals("NameNotDurable", name(FileFailure.NameNotDurable(file, FileFailure.Busy) as FileFailure))
        val busy: FileFailure = FileFailure.Busy
        assertEquals("a case of a call", name(busy))
    }

    // --- each case, made once ---

    @Test
    fun anOpenAndALockName_theirFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            seen += name(fake.openRead(path("/missing")).why())
            seen += name(fake.openRead(dir).why())
            seen += name(fake.openWrite(file, Create.New).why())
            fake.readOnly = true
            seen += name(fake.openWrite(file).why())
            fake.readOnly = false
            val held = fake.lock(file).value()
            seen += name(fake.lock(file).why())
            held.release()
            fake.descriptorLimit = 0
            seen += name(fake.openRead(file).why())
            fake.descriptorLimit = Int.MAX_VALUE
            for (why in system + FileFailure.NoSpace(ByteCount.ZERO)) {
                fake.failNext(FileCall.OpenRead, why)
                seen += name(fake.openRead(file).why())
            }
            assertEquals(
                setOf(
                    "NotFound",
                    "AlreadyExists",
                    "AccessDenied",
                    "WrongKind",
                    "ReadOnlyVolume",
                    "NoSpace",
                    "OutOfDescriptors",
                    "Locked",
                    "Busy",
                    "Unsupported",
                    "Os",
                    "PlatformSaid",
                ),
                seen,
            )
        }

    @Test
    fun metadataAndAListingNameTheirFailures() =
        runTest {
            val fake = rig()
            val fs = fake.system
            val seen = linkedSetOf<String>()
            seen += name(fs.metadata(path("/missing")).why())
            seen += name(fs.listEach(file) { _, _ -> }.why())
            fake.failNext(FileCall.List, noDescriptor)
            seen += name(fs.listEach(dir) { _, _ -> }.why())
            for (why in system) {
                fake.failNext(FileCall.Metadata, why)
                seen += name(fs.metadata(file).why())
            }
            assertEquals(
                setOf("NotFound", "WrongKind", "OutOfDescriptors", "AccessDenied", "Busy", "Unsupported", "Os", "PlatformSaid"),
                seen,
            )
        }

    @Test
    fun aChangeOfTheTreeNamesItsFailures() =
        runTest {
            val fake = rig()
            val fs = fake.system
            val seen = linkedSetOf<String>()
            seen += name(fs.delete(path("/missing")).why())
            seen += name(fs.createDirectories(path("/f/below")).why())
            seen += name(fs.delete(dir).why())
            fake.readOnly = true
            seen += name(fs.delete(file).why())
            fake.readOnly = false
            val whys =
                system + listOf(FileFailure.AlreadyExists(file), FileFailure.CrossDevice(file, dir), FileFailure.NoSpace(ByteCount.ZERO))
            for (why in whys) {
                fake.failNext(FileCall.Move, why)
                seen += name(fs.move(file, path("/g")).why())
            }
            assertEquals(
                setOf(
                    "NotFound",
                    "WrongKind",
                    "NotEmpty",
                    "ReadOnlyVolume",
                    "AlreadyExists",
                    "AccessDenied",
                    "CrossDevice",
                    "NoSpace",
                    "Busy",
                    "Unsupported",
                    "Os",
                    "PlatformSaid",
                ),
                seen,
            )
        }

    @Test
    fun theSyncOfADirectoryNamesItsFailures() =
        runTest {
            val fake = rig()
            val fs = fake.system
            val seen = linkedSetOf<String>()
            seen += name(fs.syncDirectory(path("/missing"), Durability.OnDisk).why())
            seen += name(fs.syncDirectory(file, Durability.OnDisk).why())
            fake.keeps = Durability.InSystem
            seen += name(fs.syncDirectory(dir, Durability.OnDisk).why())
            fake.keeps = Durability.OnDisk
            for (why in system + listOf(FileFailure.SyncFailed(FileFailure.Busy), noDescriptor)) {
                fake.failNext(FileCall.SyncDirectory, why)
                seen += name(fs.syncDirectory(dir, Durability.OnDisk).why())
            }
            assertEquals(
                setOf(
                    "NotFound",
                    "WrongKind",
                    "NotDurable",
                    "SyncFailed",
                    "OutOfDescriptors",
                    "AccessDenied",
                    "Busy",
                    "Unsupported",
                    "Os",
                    "PlatformSaid",
                ),
                seen,
            )
        }

    @Test
    fun aReadNamesItsFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            val scope = fake.openRead(file).value()
            seen += name(scope.read(FilePosition.Start + 10.bytes, 3.bytes) { remaining }.why())
            for (why in handleSystem) {
                fake.failNext(FileCall.Size, why)
                seen += name(scope.size().why())
            }
            val closed = fake.openRead(file).value()
            closed.close().value()
            seen += name(closed.size().why())
            assertEquals(setOf("EndOfFile", "AccessDenied", "Busy", "Os", "PlatformSaid", "Closed"), seen)
        }

    @Test
    fun aWriteNamesItsFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            val scope = fake.openWrite(file).value()
            for (why in handleSystem) {
                fake.failNext(FileCall.Write, why)
                seen += name(scope.write(FilePosition.Start, "a".toReadBuffer()).why())
            }
            fake.capacity = Extent.Bytes(4.bytes)
            seen += name(scope.write(FilePosition.Start + 10.bytes, "abcdefgh".toReadBuffer()).why())
            fake.capacity = Extent.ToEnd
            fake.readOnly = true
            seen += name(scope.truncate(0.bytes).why())
            fake.readOnly = false
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            scope.sync(Durability.OnDisk).why()
            seen += name(scope.write(FilePosition.Start, "a".toReadBuffer()).why())
            val closed = fake.openWrite(file).value()
            closed.close().value()
            seen += name(closed.truncate(0.bytes).why())
            assertEquals(setOf("AccessDenied", "Busy", "Os", "PlatformSaid", "NoSpace", "ReadOnlyVolume", "SyncFailed", "Closed"), seen)
        }

    @Test
    fun anAppendNamesItsFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            val scope = fake.openAppend(file).value()
            for (why in handleSystem) {
                fake.failNext(FileCall.Append, why)
                seen += name(scope.append("a".toReadBuffer()).why())
            }
            fake.capacity = Extent.Bytes(0.bytes)
            seen += name(scope.append("abc".toReadBuffer()).why())
            fake.capacity = Extent.Bytes(12.bytes)
            seen += name(scope.append("abcdef".toReadBuffer()).why())
            fake.capacity = Extent.ToEnd
            fake.readOnly = true
            seen += name(scope.append("a".toReadBuffer()).why())
            fake.readOnly = false
            fake.keeps = Durability.InSystem
            seen += name(scope.append(emptyList<ReadBuffer>(), Durability.OnDisk).why())
            fake.keeps = Durability.OnDisk
            val closed = fake.openAppend(file).value()
            closed.close().value()
            seen += name(closed.append("a".toReadBuffer()).why())
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            scope.sync(Durability.OnDisk).why()
            seen += name(scope.append("a".toReadBuffer()).why())
            assertEquals(
                setOf(
                    "AccessDenied",
                    "Busy",
                    "Os",
                    "PlatformSaid",
                    "NoSpace",
                    "AppendFailed",
                    "ReadOnlyVolume",
                    "NotDurable",
                    "Closed",
                    "SyncFailed",
                ),
                seen,
            )
        }

    @Test
    fun aSyncNamesItsFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            val scope = fake.openWrite(file).value()
            fake.failNext(FileCall.Sync, FileFailure.Busy)
            seen += name(scope.sync(Durability.OnDisk).why())
            fake.keeps = Durability.InSystem
            seen += name(scope.sync(Durability.OnDisk).why())
            fake.keeps = Durability.OnDisk
            val closed = fake.openWrite(file).value()
            closed.close().value()
            seen += name(closed.sync(Durability.OnDisk).why())
            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
            seen += name(scope.sync(Durability.OnDisk).why())
            assertEquals(setOf("Busy", "NotDurable", "Closed", "SyncFailed"), seen)
        }

    @Test
    fun aCloseNamesItsFailures() =
        runTest {
            val fake = rig()
            val seen = linkedSetOf<String>()
            for (why in listOf(FileFailure.NoSpace(ByteCount.ZERO), FileFailure.Os(OsCode(5)), FileFailure.PlatformSaid("words"))) {
                val scope = fake.openWrite(file).value()
                fake.failNext(FileCall.Close, why)
                seen += name(scope.close().why())
            }
            assertEquals(setOf("NoSpace", "Os", "PlatformSaid"), seen)
        }

    @Test
    fun readingAWholeFileNamesItsFailures() =
        runTest {
            val fake = rig()
            val fs = fake.system
            val seen = linkedSetOf<String>()
            seen += name(fs.readWhole(path("/missing"), 100.bytes).why())
            seen += name(fs.readWhole(dir, 100.bytes).why())
            seen += name(fs.readWhole(file, 9.bytes).why())
            fake.descriptorLimit = 0
            seen += name(fs.readWhole(file, 100.bytes).why())
            fake.descriptorLimit = Int.MAX_VALUE
            for (why in system) {
                fake.failNext(FileCall.OpenRead, why)
                seen += name(fs.readWhole(file, 100.bytes).why())
            }
            assertEquals(
                setOf(
                    "NotFound",
                    "WrongKind",
                    "LargerThanAsked",
                    "OutOfDescriptors",
                    "AccessDenied",
                    "Busy",
                    "Unsupported",
                    "Os",
                    "PlatformSaid",
                ),
                seen,
            )
        }

    @Test
    fun aScriptedFailureThatTheCallCannotAnswerIsRefused() {
        val fake = rig()
        assertFailsWith<IllegalArgumentException> { fake.failNext(FileCall.Size, FileFailure.NotEmpty(dir)) }
        assertFailsWith<IllegalArgumentException> { fake.failNext(FileCall.OpenRead, FileFailure.Closed) }
        assertFailsWith<IllegalArgumentException> { fake.failNext(FileCall.Append, FileFailure.Locked(file)) }
        fake.failNext(FileCall.Append, FileFailure.AppendFailed(FilePosition.Start, 1.bytes, FileFailure.Busy))
    }

    @Test
    fun aPlatformWithNoFilesAnswersUnsupportedToEveryCall() =
        runTest {
            val engine = UnsupportedFileEngine
            assertIs<FileFailure.Unsupported>(engine.openRead(file).why())
            assertIs<FileFailure.Unsupported>(engine.metadata(file).why())
            assertIs<FileFailure.Unsupported>(engine.createDirectories(file).why())
            assertIs<FileFailure.Unsupported>(engine.syncDirectory(file, Durability.OnDisk).why())
            assertIs<FileFailure.Unsupported>(engine.lock(file).why())
        }
}
