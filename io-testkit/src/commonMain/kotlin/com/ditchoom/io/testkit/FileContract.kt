@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.file.AppendScope
import com.ditchoom.file.Create
import com.ditchoom.file.Durability
import com.ditchoom.file.FileFailure
import com.ditchoom.file.FileFeature
import com.ditchoom.file.FileKind
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.FileWriter
import com.ditchoom.file.Missing
import com.ditchoom.file.ReadAt
import com.ditchoom.file.ReadScope
import com.ditchoom.file.WriteScope
import com.ditchoom.file.append
import com.ditchoom.file.appender
import com.ditchoom.file.lock
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.file.reader
import com.ditchoom.file.replace
import com.ditchoom.file.write
import com.ditchoom.file.writer
import com.ditchoom.io.ByteOut
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.copy
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.testkit.contract.mustSucceed
import com.ditchoom.io.testkit.edge.MemoryKind
import com.ditchoom.io.testkit.edge.PayloadKind
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** A file system under test, and a directory in it that the test owns and may fill. */
class FileRig(
    val fs: FileSystem,
    val dir: FilePath,
)

/** What a [FileContract] expects of [FileSystem.syncDirectory]. */
enum class DirectorySyncSupport {
    /** It syncs. */
    Supported,

    /** It answers [FileFailure.Unsupported]. */
    Refused,
}

/**
 * What every [FileSystem] does, whichever engine it is: the in-memory fake, a platform's own. Each engine subclasses it
 * once, saying how to make a fresh file system and an empty directory in it ([rig]), and inherits one test per rule: the
 * typed failures for each mistake, positioned reads and writes, append, rename and replace, and the stream views
 * (`reader`, `writer`, `appender`) that make a file a byte source and sink. The checks run under JUnit 4 and JUnit 5 alike.
 */
@Suppress("NOT_GIVEN_BACK") // a check that fails keeps its few bytes: the test is over
abstract class FileContract {
    /** A fresh file system, and an empty directory in it; called once per test. */
    protected abstract suspend fun rig(): FileRig

    /** Whether this engine's platform has a call that syncs a directory; Windows has none. */
    protected open val directorySync: DirectorySyncSupport get() = DirectorySyncSupport.Supported

    private fun FileRig.path(name: String): FilePath = dir.resolve(name).fold({ it }, { error("not a path: $name: $it") })

    private fun text(value: String): ReadBuffer = value.toReadBuffer()

    private suspend fun ReadScope.all(): String {
        val size = size().fold({ it }, { error("size failed: $it") })
        val into = BufferFactory.Default.allocate(maxOf(size.inWholeBytes, 1L).toInt().bytes)
        var at = FilePosition.Start
        while (into.hasRemaining()) {
            val got = read(at, into).fold({ it }, { error("read failed: $it") })
            if (got.isEnd) break
            at += got.count.bytes
        }
        into.resetForRead()
        // The buffer is this check's own: wasm's linear memory is not garbage collected.
        return into.readText(into.remaining()).also { into.freeIfNeeded() }
    }

    private suspend fun FileRig.seed(
        name: String,
        content: String,
    ): FilePath {
        val path = path(name)
        fs
            .write(path, Create.New) { write(FilePosition.Start, text(content)) }
            .fold({ }, { error("seed failed: $it") })
        return path
    }

    private suspend fun FileRig.contentOf(name: String): String =
        fs
            .read(path(name)) { Outcome.ok(all()) }
            .fold({ it }, { error("read open failed: $it") })

    private inline fun <reified F> Outcome<*, *>.failure(): F = fold({ error("expected a failure, got $it") }, { assertIs<F>(it) })

    @Test
    @JupiterTest
    fun whatIsWrittenIsReadBack() =
        runTest {
            val rig = rig()
            val path = rig.path("a.txt")
            rig.fs
                .write(
                    path,
                    Create.New,
                ) {
                    assertEquals(5.bytes, write(FilePosition.Start, text("hello")).fold({ it }, { e -> error("$e") }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("hello", rig.contentOf("a.txt"))
            assertEquals(5.bytes, rig.fs.metadata(path).fold({ it.size }, { error("$it") }))
            assertEquals(FileKind.File, rig.fs.metadata(path).fold({ it.kind }, { error("$it") }))
        }

    @Test
    @JupiterTest
    fun aWriteBeyondTheEndZeroFillsTheGap() =
        runTest {
            val rig = rig()
            val path = rig.seed("gap", "ab")
            rig.fs.write(path) { write(FilePosition.Start + 5.bytes, text("cd")) }.fold({ }, { error("$it") })
            assertEquals("ab\u0000\u0000\u0000cd", rig.contentOf("gap"))
        }

    @Test
    @JupiterTest
    fun positionedWritesOverwriteInPlace() =
        runTest {
            val rig = rig()
            val path = rig.seed("p", "0123456789")
            rig.fs.write(path) { write(FilePosition.Start + 3.bytes, text("xyz")) }.fold({ }, { error("$it") })
            assertEquals("012xyz6789", rig.contentOf("p"))
        }

    @Test
    @JupiterTest
    fun aReadAtTheEndIsTheEndAndOneInsideIsTheBytes() =
        runTest {
            val rig = rig()
            val path = rig.seed("r", "abcdef")
            rig.fs
                .read(path) {
                    val into = BufferFactory.Default.allocate(3.bytes)
                    val got = read(FilePosition.Start + 2.bytes, into).fold({ it }, { error("$it") })
                    assertEquals(3, got.count)
                    into.resetForRead()
                    assertEquals("cde", into.readText(3))
                    val past = BufferFactory.Default.allocate(3.bytes)
                    assertTrue(read(FilePosition.Start + 6.bytes, past).fold({ it }, { error("$it") }).isEnd)
                    assertEquals(0, past.position(), "nothing was written into the buffer at the end")
                    into.freeIfNeeded()
                    past.freeIfNeeded()
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    /** A full buffer is not the end of a file: the read does not ask the file, whatever is at the place. */
    @Test
    @JupiterTest
    fun aReadWithNoRoomLeftIsNoRoomAndNeverTheEnd() =
        runTest {
            val rig = rig()
            val path = rig.seed("n", "abcdef")
            rig.fs
                .read(path) {
                    val full = BufferFactory.Default.allocate(4.bytes)
                    repeat(4) { full.writeByte(1) }
                    // Inside the file, at its end and far past it: the same answer.
                    for (place in listOf(0L, 6L, 1000L)) {
                        val answer = read(FilePosition.Start + place.bytes, full).ok()
                        assertEquals(ReadAt.NoRoom, answer, "at $place")
                        assertFalse(answer.isEnd, "no room is not the end of the file (at $place)")
                        assertEquals(0, answer.count)
                        assertEquals(4, full.position(), "nothing moved (at $place)")
                    }
                    // With room again the same file is read as before.
                    full.resetForWrite()
                    assertEquals(4, read(FilePosition.Start, full).ok().count)
                    full.freeIfNeeded()
                    Outcome.Ok
                }.ok()
        }

    @Test
    @JupiterTest
    fun theLentReadSeesTheBytesInPlaceAndTheEndIsEndOfFile() =
        runTest {
            val rig = rig()
            val path = rig.seed("l", "0123456789")
            rig.fs
                .read(path) {
                    assertEquals(
                        "345",
                        read(FilePosition.Start + 3.bytes, 3.bytes) { readString(3) }.fold({ it }, { error("$it") }),
                    )
                    assertSame(
                        FileFailure.EndOfFile,
                        read(FilePosition.Start + 10.bytes, 3.bytes) { remaining }.fold({ error("lent at the end") }, { it }),
                    )
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    @Test
    @JupiterTest
    fun truncateCutsAndExtendsWithZeros() =
        runTest {
            val rig = rig()
            val path = rig.seed("t", "abcdef")
            rig.fs.write(path) { truncate(2.bytes) }.fold({ }, { error("$it") })
            assertEquals("ab", rig.contentOf("t"))
            rig.fs.write(path) { truncate(4.bytes) }.fold({ }, { error("$it") })
            assertEquals("ab\u0000\u0000", rig.contentOf("t"))
        }

    @Test
    @JupiterTest
    fun appendsLandAtTheEndInOrderAndSayWhere() =
        runTest {
            val rig = rig()
            val path = rig.path("log")
            val landed =
                rig.fs
                    .append(path) {
                        Outcome.ok(
                            listOf("one", "two", "three").map { append(text(it)).fold({ at -> at.fromStart }, { e -> error("$e") }) },
                        )
                    }.fold({ it }, { error("$it") })
            assertEquals(listOf(0L, 3L, 6L), landed)
            assertEquals("onetwothree", rig.contentOf("log"))
            rig.fs.append(path) { append(text("!")) }.fold({ }, { error("$it") })
            assertEquals("onetwothree!", rig.contentOf("log"))
        }

    @Test
    @JupiterTest
    fun twoAppendersOfOneFileEachSayWhereTheirOwnBytesLanded() =
        runTest {
            val rig = rig()
            val path = rig.seed("both", "head")
            rig.fs
                .append(path) {
                    val first = this
                    rig.fs.append(path) {
                        val landed = listOf(first to "a", this to "bbb", this to "cc", first to "dddd", first to "e", this to "f")
                        Outcome.ok(landed.map { (scope, bytes) -> scope.append(text(bytes)).ok().fromStart })
                    }
                }.ok()
                .let { assertEquals(listOf(4L, 5L, 8L, 10L, 14L, 15L), it) }
            assertEquals("headabbbccddddef", rig.contentOf("both"))
        }

    @Test
    @JupiterTest
    fun openingWhatIsNotThereOrIsThereAlreadyAnswersTyped() =
        runTest {
            val rig = rig()
            val missing = rig.path("nope")
            assertEquals(
                missing.text,
                rig.fs
                    .read(missing) { Outcome.Ok }
                    .failure<FileFailure.NotFound>()
                    .path.text,
            )
            rig.fs.write(missing, Create.Existing) { Outcome.Ok }.failure<FileFailure.NotFound>()
            val there = rig.seed("there", "x")
            rig.fs.write(there, Create.New) { Outcome.Ok }.failure<FileFailure.AlreadyExists>()
            rig.fs.append(there, Create.New) { Outcome.Ok }.failure<FileFailure.AlreadyExists>()
            rig.fs.read(rig.path("no/such/dir/file")) { Outcome.Ok }.failure<FileFailure.NotFound>()
        }

    @Test
    @JupiterTest
    fun aDirectoryIsNotOpenedAsAFileNorAFileAsADirectory() =
        runTest {
            val rig = rig()
            val dir = rig.path("d")
            rig.fs.createDirectories(dir).fold({ }, { error("$it") })
            assertEquals(
                FileKind.Directory,
                rig.fs
                    .read(dir) { Outcome.Ok }
                    .failure<FileFailure.WrongKind>()
                    .found,
            )
            // Asked to make the file, the name is taken, whatever has it.
            rig.fs.write(dir, Create.New) { Outcome.Ok }.failure<FileFailure.AlreadyExists>()
            rig.fs.append(dir, Create.New) { Outcome.Ok }.failure<FileFailure.AlreadyExists>()
            val file = rig.seed("f", "x")
            assertEquals(
                FileKind.File,
                rig.fs
                    .listEach(file) { _, _ -> }
                    .failure<FileFailure.WrongKind>()
                    .found,
            )
        }

    @Test
    @JupiterTest
    fun aScopeKeptPastItsBlockAnswersClosed() =
        runTest {
            val rig = rig()
            val path = rig.seed("c", "abc")
            var kept: WriteScope? = null
            rig.fs.write(path) { Outcome.ok(also { kept = it }) }.fold({ }, { error("$it") })
            val file = kept ?: error("the block ran")
            file.size().failure<FileFailure.Closed>()
            file.write(FilePosition.Start, text("z")).failure<FileFailure.Closed>()
            file.sync(Durability.Ordered).failure<FileFailure.Closed>()
        }

    @Test
    @JupiterTest
    fun aSyncReachesAtLeastTheDurabilityAskedFor() =
        runTest {
            val rig = rig()
            val path = rig.seed("s", "abc")
            rig.fs
                .write(path) {
                    for (durability in Durability.entries) assertTrue(sync(durability).ok() >= durability, "$durability")
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            rig.fs
                .append(path) {
                    append(text("d"), Durability.Ordered).fold({ }, { error("$it") })
                    sync(Durability.OnDisk)
                }.fold({ }, { error("$it") })
        }

    @Test
    @JupiterTest
    fun deleteRemovesAndSaysWhatItCannot() =
        runTest {
            val rig = rig()
            val path = rig.seed("gone", "x")
            rig.fs.delete(path).fold({ }, { error("$it") })
            rig.fs.metadata(path).failure<FileFailure.NotFound>()
            rig.fs.delete(path).failure<FileFailure.NotFound>()
            rig.fs.delete(path, Missing.Ignore).fold({ }, { error("$it") })
            val dir = rig.path("full")
            rig.fs.createDirectories(dir).fold({ }, { error("$it") })
            rig.seed("full/child", "x")
            rig.fs.delete(dir).failure<FileFailure.NotEmpty>()
        }

    @Test
    @JupiterTest
    fun moveRenamesAndReplacesATargetFile() =
        runTest {
            val rig = rig()
            val from = rig.seed("from", "new")
            val to = rig.seed("to", "old")
            rig.fs.move(from, to).fold({ }, { error("$it") })
            assertEquals("new", rig.contentOf("to"))
            rig.fs.metadata(from).failure<FileFailure.NotFound>()
            rig.fs.move(from, rig.path("elsewhere")).failure<FileFailure.NotFound>()
        }

    @Test
    @JupiterTest
    fun aMoveThatSomethingIsInTheWayOfNamesWhatIsInTheWay() =
        runTest {
            val rig = rig()
            val file = rig.seed("file", "x")
            val dir = rig.path("dir")
            val full = rig.path("full")
            for (each in listOf(dir, full)) rig.fs.createDirectories(each).ok()
            rig.seed("full/child", "x")
            val onDirectory = rig.fs.move(file, dir).failure<FileFailure.WrongKind>()
            assertEquals(dir.text to FileKind.Directory, onDirectory.path.text to onDirectory.found)
            assertEquals(
                full.text,
                rig.fs
                    .move(dir, full)
                    .failure<FileFailure.NotEmpty>()
                    .path.text,
            )
            val onFile = rig.fs.move(dir, file).failure<FileFailure.WrongKind>()
            assertEquals(file.text to FileKind.File, onFile.path.text to onFile.found)
        }

    /** What a caller's own code throws. */
    private class OwnFailure : RuntimeException()

    @Test
    @JupiterTest
    fun whatTheBlockOfAListingThrowsReachesItsCaller() =
        runTest {
            val rig = rig()
            rig.seed("one", "1")
            val own = OwnFailure()
            val answer =
                try {
                    rig.fs.listEach(rig.dir) { _, _ -> throw own }
                } catch (e: OwnFailure) {
                    e
                }
            assertSame<Any?>(own, answer)
        }

    @Test
    @JupiterTest
    fun aFileWithTheLongestNameThereIsCanBeReplaced() =
        runTest {
            val rig = rig()
            // 255 bytes, of one and of three each.
            for (name in listOf("n".repeat(255), "\u20AC".repeat(85))) {
                val path = rig.seed(name, "old")
                rig.fs.replace(path, Durability.InSystem) { write(FilePosition.Start, text("new")) }.ok()
                assertEquals("new", rig.contentOf(name))
            }
        }

    @Test
    @JupiterTest
    fun createDirectoriesMakesEveryMissingOneAndRepeatsHarmlessly() =
        runTest {
            val rig = rig()
            val deep = rig.path("a/b/c")
            rig.fs.createDirectories(deep).fold({ }, { error("$it") })
            rig.fs.createDirectories(deep).fold({ }, { error("$it") })
            assertEquals(FileKind.Directory, rig.fs.metadata(deep).fold({ it.kind }, { error("$it") }))
            val file = rig.seed("plain", "x")
            rig.fs.createDirectories(file).failure<FileFailure.WrongKind>()
        }

    @Test
    @JupiterTest
    fun listEachNamesEveryEntryOnceWithItsKind() =
        runTest {
            val rig = rig()
            rig.seed("one", "1")
            rig.seed("two", "2")
            rig.fs.createDirectories(rig.path("sub")).fold({ }, { error("$it") })
            val seen = HashMap<String, FileKind>()
            rig.fs.listEach(rig.dir) { path, kind -> seen[path.name] = kind }.fold({ }, { error("$it") })
            assertEquals(mapOf("one" to FileKind.File, "two" to FileKind.File, "sub" to FileKind.Directory), seen)
            rig.fs.listEach(rig.path("missing")) { _, _ -> }.failure<FileFailure.NotFound>()
        }

    @Test
    @JupiterTest
    fun replaceMakesTheNewFileWholeOrLeavesTheOldOne() =
        runTest {
            val rig = rig()
            val path = rig.seed("entry", "old")
            val made =
                rig.fs.replace(path, Durability.Ordered) {
                    write(FilePosition.Start, text("new!")).fold({ Outcome.ok(it) }, { Outcome.failed(it) })
                }
            when (directorySync) {
                DirectorySyncSupport.Supported -> assertEquals(4.bytes, made.fold({ it }, { error("$it") }))
                DirectorySyncSupport.Refused -> {
                    val why = made.failure<FileFailure.NameNotDurable>()
                    assertEquals(path.text, why.path.text)
                    assertIs<FileFailure.Unsupported>(why.why)
                }
            }
            assertEquals("new!", rig.contentOf("entry"))
            val failed: Outcome<Unit, Failure> =
                rig.fs.replace(path, Durability.Ordered) {
                    write(FilePosition.Start, text("half")).fold({ }, { })
                    Outcome.failed(FileFailure.ReadOnlyVolume)
                }
            failed.failure<FileFailure.ReadOnlyVolume>()
            assertEquals("new!", rig.contentOf("entry"), "a failed replace leaves the file as it was")
            val names = ArrayList<String>()
            rig.fs.listEach(rig.dir) { p, _ -> names += p.name }.fold({ }, { error("$it") })
            assertEquals(listOf("entry"), names, "and leaves nothing beside it")
        }

    @Test
    @JupiterTest
    fun whatAnInterruptedReplaceLeftDoesNotStopTheNextOnes() =
        runTest {
            val rig = rig()
            val path = rig.seed("entry", "old")
            // What a process that died in the middle of a replace leaves behind.
            rig.seed("entry.replacing", "half")
            for (next in listOf("first", "second")) {
                rig.fs
                    .replace(path, Durability.InSystem) { write(FilePosition.Start, text(next)) }
                    .ok()
                assertEquals(next, rig.contentOf("entry"))
            }
            assertEquals("half", rig.contentOf("entry.replacing"), "it could be another replace's that still runs, so it is not touched")
        }

    @Test
    @JupiterTest
    fun ofTwoReplacesAtOnceTheLastToFinishStaysAndBothAreWhole() =
        runTest {
            val rig = rig()
            val path = rig.seed("entry", "old")
            rig.fs
                .replace(path, Durability.InSystem) {
                    write(FilePosition.Start, text("out")).ok()
                    rig.fs.replace(path, Durability.InSystem) { write(FilePosition.Start, text("inner")) }.ok()
                    assertEquals("inner", rig.contentOf("entry"))
                    write(FilePosition.Start + 3.bytes, text("er"))
                }.ok()
            assertEquals("outer", rig.contentOf("entry"))
            val names = ArrayList<String>()
            rig.fs.listEach(rig.dir) { p, _ -> names += p.name }.ok()
            assertEquals(listOf("entry"), names)
        }

    @Test
    @JupiterTest
    fun replaceMakesAFileThatWasNotThere() =
        runTest {
            val rig = rig()
            val path = rig.path("fresh")
            rig.fs
                .replace(
                    path,
                    Durability.InSystem,
                ) { write(FilePosition.Start, text("v1")).fold({ Outcome.Ok }, { Outcome.failed(it) }) }
                .fold({ }, { error("$it") })
            assertEquals("v1", rig.contentOf("fresh"))
        }

    @Test
    @JupiterTest
    fun theReaderStreamsAFileThroughEveryByteInVerb() =
        runTest {
            val rig = rig()
            val big = "0123456789".repeat(20_000)
            val path = rig.seed("big", big)
            val got = StringBuilder()
            val end =
                rig.fs
                    .read(path) {
                        Outcome.ok(reader().readEach { got.append(readString()) })
                    }.fold({ it }, { error("$it") })
            assertSame(End.PeerFinished, end)
            assertEquals(big, got.toString())
            val slice =
                rig.fs
                    .read(path) {
                        val reader = reader(from = FilePosition.Start + 10.bytes, extent = Extent.Bytes(15.bytes))
                        val part = StringBuilder()
                        reader.readEach { part.append(readString()) }
                        Outcome.ok(part.toString())
                    }.fold({ it }, { error("$it") })
            assertEquals("012345678901234", slice)
        }

    @Test
    @JupiterTest
    fun theWriterAndTheAppenderTakeSendsInOrder() =
        runTest {
            val rig = rig()
            val path = rig.path("w")
            rig.fs
                .write(path, Create.New) {
                    val out = writer()
                    out.write(text("alpha ")).fold({ }, { error("$it") })
                    out.write(text("beta")).fold({ }, { error("$it") })
                    assertEquals(10L, out.position.fromStart)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("alpha beta", rig.contentOf("w"))
            rig.fs
                .append(path) {
                    val out = appender()
                    out.write(text(" gamma")).fold({ }, { error("$it") })
                    assertEquals(16L, out.position.fromStart)
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals("alpha beta gamma", rig.contentOf("w"))
        }

    /** A file has no queue of ours: nobody closes a writer, so nothing may be left in one when the block returns. */
    @Test
    @JupiterTest
    fun aQueuedValueIsInTheFileWhenQueueAnswers() =
        runTest {
            val rig = rig()
            val path = rig.path("queued")
            rig.fs
                .write(path, Create.New) {
                    val out = writer()
                    out.write("one ", Word).mustSucceed()
                    out.queue("two ", Word).mustSucceed()
                    assertEquals(8L, out.position.fromStart, "it is stored already")
                    out.write("tri ", Word).mustSucceed()
                    out.queue("last", Word)
                }.mustSucceed()
            assertEquals("one two tri last", rig.contentOf("queued"))
            rig.fs.append(path) { appender().queue(" end", Word) }.mustSucceed()
            assertEquals("one two tri last end", rig.contentOf("queued"))
        }

    @Test
    @JupiterTest
    fun aQueueAFileRefusesSaysSoItself() =
        runTest {
            val rig = rig()
            lateinit var out: FileWriter
            rig.fs.write(rig.path("closed"), Create.New) { Outcome.ok(writer().let { out = it }) }.mustSucceed()
            assertIs<End.WeClosed>(out.queue("late", Word).fold({ "ok" }, { it }))
            assertIs<End.WeClosed>(out.write("late", Word).fold({ "ok" }, { it }))
            assertEquals("", rig.contentOf("closed"))
        }

    /** Four letters. */
    private object Word : Codec<String> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: String,
            context: EncodeContext,
        ) {
            buffer.writeText(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): String = buffer.readText(4)
    }

    /** The three stream views of a file, by the rules of every other sink and source ([ByteOutContract], [ByteInContract]). */
    @Test
    @JupiterTest
    fun theWriterTheAppenderAndTheReaderMoveEveryByteOnce() =
        runTest {
            val rig = rig()
            val sinks =
                listOf<suspend (FilePath, suspend (ByteOut) -> Unit) -> Outcome<Unit, Failure>>(
                    { path, use -> rig.fs.write(path) { Outcome.ok(use(writer())) } },
                    { path, use -> rig.fs.append(path) { Outcome.ok(use(appender())) } },
                )
            val rows =
                listOf<suspend ByteOutContract.() -> String>({ everyWriteLeavesItsBufferAtItsLimit() }, { everyCopyMovesEachByteOnce() })
            for ((sink, opened) in sinks.withIndex()) {
                for ((row, write) in rows.withIndex()) {
                    val name = "sink-$sink-$row"
                    var sent = ""
                    opened(rig.path(name)) { sent = ByteOutContract(it).write() }.mustSucceed()
                    assertEquals(sent, rig.contentOf(name), name)
                    rig.fs
                        .read(rig.path(name)) { Outcome.ok(ByteInContract(reader()).whatABlockLeavesIsTheNextReads(sent)) }
                        .mustSucceed()
                }
            }
        }

    @Test
    @JupiterTest
    fun copyMovesAFileThroughByteVerbsAndStopsAtTheLimit() =
        runTest {
            val rig = rig()
            val source = rig.seed("src", "the quick brown fox".repeat(5_000))
            val size = "the quick brown fox".length * 5_000
            val moved =
                rig.fs
                    .read(source) {
                        rig.fs.write(rig.path("dst"), Create.New) { copy(this@read.reader(), writer()) }
                    }.fold({ it }, { error("$it") })
            assertEquals(size.bytes, moved)
            assertEquals(rig.contentOf("src"), rig.contentOf("dst"))
            val limited =
                rig.fs
                    .read(source) {
                        rig.fs.write(rig.path("part"), Create.New) {
                            val from = this@read.reader()
                            copy(from, writer(), Extent.Bytes(7.bytes)).also {
                                // The rest of the chunk the copy stopped inside is the reader's, kept for its next read: read
                                // it out, or its memory is never given back (wasm's linear memory is not garbage collected).
                                from.readEach { readString() }
                            }
                        }
                    }.fold({ it }, { error("$it") })
            assertEquals(7.bytes, limited)
            assertEquals("the qui", rig.contentOf("part"))
        }

    @Test
    @JupiterTest
    fun aBlockFormClosesTheHandleWhenTheBlockThrows() =
        runTest {
            val rig = rig()
            val path = rig.seed("x", "x")
            try {
                rig.fs.read<Unit>(path) { error("block threw") }.fold({ }, { })
            } catch (expected: IllegalStateException) {
                assertEquals("block threw", expected.message)
            }
            // The handle was closed: the file can be deleted and made again, and nothing is left open to see.
            rig.fs.delete(path).fold({ }, { error("$it") })
            assertNull(
                rig.fs
                    .metadata(path)
                    .fold({ null }, { it })
                    .let { if (it is Failure) null else it },
            )
            assertFalse(rig.fs.metadata(path).fold({ true }, { false }))
        }

    private fun <T> Outcome<T, Failure>.ok(): T = fold({ it }, { fail("expected an answer, got $it") })

    /** [value] in memory of its own kind: a native buffer or an array. */
    private fun text(
        value: String,
        memory: BufferFactory,
    ): ReadBuffer {
        val bytes = value.encodeToByteArray()
        val buffer = memory.allocate(maxOf(bytes.size, 1).bytes)
        for (byte in bytes) buffer.writeByte(byte)
        buffer.resetForRead()
        return buffer
    }

    @Test
    @JupiterTest
    fun aGatherAppendStoresEveryBufferInOrderAndSaysWhereTheFirstLanded() =
        runTest {
            val rig = rig()
            val path = rig.seed("log", "head")
            val parts =
                listOf(
                    text("one", BufferFactory.Default),
                    text("", BufferFactory.Default),
                    text("two", BufferFactory.managed()),
                    text("", BufferFactory.managed()),
                    text("three", BufferFactory.Default),
                )
            rig.fs
                .append(path) {
                    assertEquals(4L, append(parts, Durability.Ordered).ok().fromStart)
                    assertEquals(listOf(0, 0, 0, 0, 0), parts.map { it.remaining() }, "every position moved past what was stored")
                    assertEquals(15L, append(emptyList<ReadBuffer>()).ok().fromStart)
                    assertEquals(15L, append(listOf(text("!"))).ok().fromStart)
                    Outcome.Ok
                }.ok()
            assertEquals("headonetwothree!", rig.contentOf("log"))
            parts.forEach { it.freeIfNeeded() }
        }

    @Test
    @JupiterTest
    fun aGatherOfMoreBuffersThanOneSystemCallTakesIsStoredWhole() =
        runTest {
            val rig = rig()
            val path = rig.path("many")
            val parts = List(2_500) { text("$it,", if (it % 3 == 0) BufferFactory.managed() else BufferFactory.Default) }
            rig.fs
                .append(path) { append(parts) }
                .ok()
                .let { assertEquals(0L, it.fromStart) }
            assertEquals(List(2_500) { "$it," }.joinToString(""), rig.contentOf("many"))
            parts.forEach { it.freeIfNeeded() }
        }

    @Test
    @JupiterTest
    fun appendsFromManyCoroutinesEachLandWholeWhereTheySay() =
        runTest {
            val rig = rig()
            val path = rig.path("shared")
            val landed =
                rig.fs
                    .append(path) {
                        Outcome.ok(
                            List(64) { n ->
                                async {
                                    val record = "<$n:" + "x".repeat(n * 7) + ">"
                                    val half = record.length / 2
                                    val parts = listOf(text(record.substring(0, half)), text(record.substring(half)))
                                    val answer = if (n % 2 == 0) append(parts) else append(text(record))
                                    record to answer.ok().fromStart.toInt()
                                }
                            }.awaitAll(),
                        )
                    }.ok()
            val content = rig.contentOf("shared")
            for ((record, at) in landed) assertEquals(record, content.substring(at, at + record.length))
            assertEquals(landed.sumOf { it.first.length }, content.length)
        }

    @Test
    @JupiterTest
    fun aFileCutAtAnyByteOfARecordIsAppendedToFromTheCut() =
        runTest {
            val rig = rig()
            val path = rig.path("cut")
            val record = "LEN:payload#sum"
            rig.fs.append(path) { append(listOf(text("LEN:"), text("payload"), text("#sum"))) }.ok()
            for (cut in record.length downTo 0) {
                rig.fs.write(path) { truncate(cut.bytes) }.ok()
                val at = rig.fs.append(path, Create.Existing) { append(listOf(text("ne"), text("xt")), Durability.Ordered) }
                assertEquals(cut.toLong(), at.ok().fromStart)
                assertEquals(record.substring(0, cut) + "next", rig.contentOf("cut"))
                rig.fs
                    .write(path) {
                        truncate(0.bytes).fold({ write(FilePosition.Start, text(record)) }, { Outcome.failed(it) })
                    }.ok()
            }
        }

    @Test
    @JupiterTest
    fun aDirectoryIsSyncedAtEveryDurabilityAndNothingElseIs() =
        runTest {
            val rig = rig()
            val file = rig.seed("f", "x")
            for (durability in Durability.entries) {
                val answer = rig.fs.syncDirectory(rig.dir, durability)
                if (durability == Durability.InSystem || directorySync == DirectorySyncSupport.Supported) {
                    assertTrue(answer.ok() >= durability, "$durability")
                } else {
                    assertEquals(FileFeature.DirectorySync, answer.failure<FileFailure.Unsupported>().what)
                }
            }
            assertEquals(
                FileKind.File,
                rig.fs
                    .syncDirectory(file, Durability.Ordered)
                    .failure<FileFailure.WrongKind>()
                    .found,
            )
            rig.fs.syncDirectory(rig.path("missing"), Durability.Ordered).failure<FileFailure.NotFound>()
        }

    private suspend fun FileRig.refused(path: FilePath) =
        assertEquals(
            path.text,
            fs
                .lock<Unit>(path) { fail("a second owner") }
                .failure<FileFailure.Locked>()
                .path.text,
        )

    @Test
    @JupiterTest
    fun aLockHasOneOwnerInThisProcessWhateverNameItIsAskedForByAndIsGivenUpWithItsBlock() =
        runTest {
            val rig = rig()
            val store = rig.path("store")
            rig.fs.createDirectories(store).ok()
            val again = FilePath.of("${rig.dir.text}/./store/").ok()
            val answer =
                rig.fs.lock(store) {
                    rig.refused(store)
                    rig.refused(again)
                    Outcome.ok("done")
                }
            assertEquals("done", answer.ok())
            val own: Outcome<Unit, Failure> = rig.fs.lock(again) { Outcome.failed(FileFailure.Closed) }
            own.failure<FileFailure.Closed>()
            assertFailsWith<OwnFailure> { rig.fs.lock<Unit>(store) { throw OwnFailure() }.fold({ }, { }) }
            rig.fs.lock(store) { Outcome.Ok }.ok()
        }

    @Test
    @JupiterTest
    fun aLockedFileAndTheDirectoryItIsInAreTwoLocksAndTheDataStaysUsable() =
        runTest {
            val rig = rig()
            val file = rig.seed("data", "abc")
            rig.fs
                .lock(rig.dir) {
                    rig.fs
                        .lock(file) {
                            assertEquals("abc", rig.contentOf("data"))
                            rig.fs.append(file) { append(text("d"), Durability.OnDisk) }.ok()
                            rig.refused(file)
                            rig.refused(rig.dir)
                            Outcome.Ok
                        }.ok()
                    rig.fs.lock(file) { Outcome.Ok }.ok()
                    rig.refused(rig.dir)
                    Outcome.Ok
                }.ok()
        }

    @Test
    @JupiterTest
    fun whatIsReadWithoutNamingItsMemoryTakesItFromTheFactoryTheFilesWereGiven() =
        runTest {
            val rig = rig()
            val file = rig.seed("memory", "abcdef")
            var given = 0
            val counting =
                object : BufferFactory by BufferFactory.Default {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer {
                        given++
                        return BufferFactory.Default.allocate(size, byteOrder)
                    }
                }
            val fs = rig.fs.withBufferFactory(counting)

            suspend fun ReadScope.takesOneChunkEach(): Outcome<Unit, Failure> {
                val before = given
                read(FilePosition.Start, 3.bytes) { skip() }.ok()
                assertEquals(1, given - before, "a lent read")
                val seen = reader().read { remaining }.ok()
                assertEquals(6, seen)
                assertTrue(given - before >= 2, "a stream")
                return Outcome.Ok
            }
            fs.read(file) { takesOneChunkEach() }.ok()
            fs.write(file) { takesOneChunkEach() }.ok()
            // The same files and the same locks, whatever their memory.
            fs
                .lock(file) {
                    rig.refused(file)
                    Outcome.Ok
                }.ok()
        }

    @Test
    @JupiterTest
    fun aLockOfWhatIsNotThereIsNotFoundAndMakesNothing() =
        runTest {
            val rig = rig()
            rig.fs.lock(rig.path("missing")) { Outcome.Ok }.failure<FileFailure.NotFound>()
            val names = ArrayList<String>()
            rig.fs.listEach(rig.dir) { p, _ -> names += p.name }.ok()
            assertEquals(emptyList(), names)
        }

    /** Bytes that show a missing, a doubled and a shifted one. */
    private fun numbered(size: Int) = ByteArray(size) { (it * 7 + it / 251).toByte() }

    private suspend fun FileRig.bytesOf(name: String): ByteArray =
        fs
            .read(path(name)) {
                val into = BufferFactory.managed().allocate(maxOf(size().ok().toIntOrThrow(), 1).bytes)
                var at = FilePosition.Start
                while (into.hasRemaining()) {
                    val got = read(at, into).ok()
                    if (got.isEnd) break
                    at += got.count.bytes
                }
                into.resetForRead()
                Outcome.ok(ByteArray(into.remaining()) { into.readByte() })
            }.ok()

    @Test
    @JupiterTest
    fun everyKindOfBufferIsWrittenAndAppended() =
        runTest {
            val rig = rig()
            val bytes = numbered(3_000)
            for (kind in PayloadKind.entries) {
                rig.fs
                    .write(rig.path("w$kind"), Create.New) {
                        kind.lend(bytes) { payload ->
                            assertEquals(bytes.size.bytes, write(FilePosition.Start, payload).ok(), "$kind")
                            assertEquals(0, payload.remaining(), "$kind: its position moved past what was written")
                        }
                        Outcome.Ok
                    }.ok()
                assertContentEquals(bytes, rig.bytesOf("w$kind"), "$kind written")
                rig.fs
                    .append(rig.path("a$kind"), Create.New) {
                        kind.lend(bytes) { payload ->
                            assertEquals(0L, append(payload, Durability.Ordered).ok().fromStart)
                            assertEquals(0, payload.remaining(), "$kind: its position moved past what was appended")
                        }
                        Outcome.Ok
                    }.ok()
                assertContentEquals(bytes, rig.bytesOf("a$kind"), "$kind appended")
            }
        }

    @Test
    @JupiterTest
    fun everyKindOfBufferIsAPartOfOneGather() =
        runTest {
            val rig = rig()
            val path = rig.path("gather")
            val kinds = PayloadKind.entries + PayloadKind.entries.reversed()
            val parts = kinds.indices.map { numbered(300 + it) }

            suspend fun AppendScope.withAll(payloads: List<ReadBuffer>) {
                if (payloads.size < kinds.size) {
                    kinds[payloads.size].lend(parts[payloads.size]) { withAll(payloads + it) }
                } else {
                    assertEquals(0L, append(payloads).ok().fromStart)
                    assertEquals(kinds.map { 0 }, payloads.map { it.remaining() })
                }
            }
            rig.fs
                .append(path, Create.New) {
                    withAll(emptyList())
                    Outcome.Ok
                }.ok()
            assertContentEquals(parts.reduce { all, part -> all + part }, rig.bytesOf("gather"))
        }

    @Test
    @JupiterTest
    fun everyKindOfBufferIsReadIntoAndAPoolHasThemAllBack() =
        runTest {
            val rig = rig()
            val bytes = numbered(200_000)
            val path = rig.path("r")
            rig.fs.write(path, Create.New) { write(FilePosition.Start, bytes(bytes)) }.ok()

            suspend fun ReadScope.takesTheBytes(
                room: PlatformBuffer,
                target: WriteBuffer,
                what: String,
            ) {
                val size = target.remaining()
                val from = target.position()
                assertEquals(size, read(FilePosition.Start + 5.bytes, target).ok().count, what)
                assertEquals(from + size, target.position(), "$what: its position moved past what was read")
                room.position(0)
                room.setLimit(size)
                assertContentEquals(bytes.copyOfRange(5, 5 + size), ByteArray(size) { room.readByte() }, what)
            }
            rig.fs
                .read(path) {
                    for (kind in MemoryKind.entries) {
                        val memory = kind.memory()
                        for (way in listOf("itself", "a slice", "hidden")) {
                            val room = memory.factory.allocate(4_000.bytes)
                            room.setLimit(4_000)
                            when (way) {
                                "itself" -> takesTheBytes(room, room, "$kind, $way")
                                "a slice" -> {
                                    val slice = room.slice()
                                    takesTheBytes(room, slice, "$kind, $way")
                                    // A pool's slice holds the pool's buffer until it is freed itself.
                                    slice.freeIfNeeded()
                                }
                                else -> takesTheBytes(room, HiddenRoom(room), "$kind, $way")
                            }
                            room.freeIfNeeded()
                        }
                        val streamed = ArrayList<Byte>(bytes.size)
                        reader(memory = memory.factory).readEach { while (remaining > 0) streamed += readByte() }
                        assertContentEquals(bytes, streamed.toByteArray(), "$kind streamed")
                        rig.fs
                            .read(path) { reader(memory = memory.factory).read { readByte() } }
                            .ok()
                        assertEquals(
                            bytes[9],
                            read(FilePosition.Start + 9.bytes, 1.bytes, memory.factory) { readByte() }.ok(),
                            "$kind lent",
                        )
                        memory.assertHome()
                    }
                    Outcome.Ok
                }.ok()
        }

    private fun bytes(of: ByteArray): ReadBuffer {
        val buffer = BufferFactory.managed().allocate(of.size.bytes)
        for (byte in of) buffer.writeByte(byte)
        buffer.resetForRead()
        return buffer
    }

    /** Room that shows neither an address nor an array, as an application's own wrapper: it can only be written to. */
    private class HiddenRoom(
        inner: WriteBuffer,
    ) : WriteBuffer by inner
}
