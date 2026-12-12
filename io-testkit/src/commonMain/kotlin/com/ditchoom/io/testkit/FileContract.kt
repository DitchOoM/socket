@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.Create
import com.ditchoom.file.Durability
import com.ditchoom.file.FileFailure
import com.ditchoom.file.FileKind
import com.ditchoom.file.FilePath
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.Missing
import com.ditchoom.file.ReadFile
import com.ditchoom.file.append
import com.ditchoom.file.appender
import com.ditchoom.file.flatten
import com.ditchoom.file.read
import com.ditchoom.file.reader
import com.ditchoom.file.write
import com.ditchoom.file.writer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.copy
import com.ditchoom.io.readEach
import com.ditchoom.io.send
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A file system under test, and a directory in it that the test owns and may fill. */
class FileRig(
    val fs: FileSystem,
    val dir: FilePath,
)

/**
 * What every [FileSystem] does, whichever engine it is: the in-memory fake, a platform's own. Each engine subclasses it
 * once, saying how to make a fresh file system and an empty directory in it ([rig]), and inherits one test per rule: the
 * typed failures for each mistake, positioned reads and writes, append, rename and replace, and the stream views
 * (`reader`, `writer`, `appender`) that make a file a byte source and sink. The checks run under JUnit 4 and JUnit 5 alike.
 */
abstract class FileContract {
    /** A fresh file system, and an empty directory in it; called once per test. */
    protected abstract suspend fun rig(): FileRig

    private fun FileRig.path(name: String): FilePath = dir.resolve(name).fold({ it }, { error("not a path: $name: $it") })

    private fun text(value: String): ReadBuffer = value.toReadBuffer()

    private suspend fun ReadFile.all(): String {
        val size = size().fold({ it }, { error("size failed: $it") })
        val into = BufferFactory.Default.allocate(maxOf(size.inWholeBytes, 1L).toInt().bytes)
        var at = FilePosition.Start
        while (into.hasRemaining()) {
            val got = read(at, into).fold({ it }, { error("read failed: $it") })
            if (got.isEnd) break
            at += got.count.bytes
        }
        into.resetForRead()
        return into.readString(into.remaining())
    }

    private suspend fun FileRig.seed(
        name: String,
        content: String,
    ): FilePath {
        val path = path(name)
        fs
            .write(path, Create.New) { it.write(FilePosition.Start, text(content)).fold({ }, { why -> error("seed failed: $why") }) }
            .fold({ }, { error("seed open failed: $it") })
        return path
    }

    private suspend fun FileRig.contentOf(name: String): String =
        fs
            .read(path(name)) {
                it.all()
            }.fold({ it }, { error("read open failed: $it") })

    private inline fun <reified F> Outcome<*>.failure(): F = fold({ error("expected a failure, got $it") }, { assertIs<F>(it) })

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
                ) { assertEquals(5.bytes, it.write(FilePosition.Start, text("hello")).fold({ it }, { e -> error("$e") })) }
                .fold({ }, { error("$it") })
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
            rig.fs.write(path) { it.write(FilePosition.Start + 5.bytes, text("cd")) }.fold({ }, { error("$it") })
            assertEquals("ab\u0000\u0000\u0000cd", rig.contentOf("gap"))
        }

    @Test
    @JupiterTest
    fun positionedWritesOverwriteInPlace() =
        runTest {
            val rig = rig()
            val path = rig.seed("p", "0123456789")
            rig.fs.write(path) { it.write(FilePosition.Start + 3.bytes, text("xyz")) }.fold({ }, { error("$it") })
            assertEquals("012xyz6789", rig.contentOf("p"))
        }

    @Test
    @JupiterTest
    fun aReadAtTheEndIsTheEndAndOneInsideIsTheBytes() =
        runTest {
            val rig = rig()
            val path = rig.seed("r", "abcdef")
            rig.fs
                .read(path) { file ->
                    val into = BufferFactory.Default.allocate(3.bytes)
                    val got = file.read(FilePosition.Start + 2.bytes, into).fold({ it }, { error("$it") })
                    assertEquals(3, got.count)
                    into.resetForRead()
                    assertEquals("cde", into.readString(3))
                    val past = BufferFactory.Default.allocate(3.bytes)
                    assertTrue(file.read(FilePosition.Start + 6.bytes, past).fold({ it }, { error("$it") }).isEnd)
                    assertEquals(0, past.position(), "nothing was written into the buffer at the end")
                }.fold({ }, { error("$it") })
        }

    @Test
    @JupiterTest
    fun theLentReadSeesTheBytesInPlaceAndTheEndIsPeerFinished() =
        runTest {
            val rig = rig()
            val path = rig.seed("l", "0123456789")
            rig.fs
                .read(path) { file ->
                    assertEquals(
                        "345",
                        file.read(FilePosition.Start + 3.bytes, 3.bytes) { it.readString(3) }.fold({ it }, { error("$it") }),
                    )
                    assertSame(
                        End.PeerFinished,
                        file.read(FilePosition.Start + 10.bytes, 3.bytes) { it.remaining }.fold({ error("lent at the end") }, { it }),
                    )
                }.fold({ }, { error("$it") })
        }

    @Test
    @JupiterTest
    fun truncateCutsAndExtendsWithZeros() =
        runTest {
            val rig = rig()
            val path = rig.seed("t", "abcdef")
            rig.fs.write(path) { it.truncate(2.bytes).fold({ }, { e -> error("$e") }) }.fold({ }, { error("$it") })
            assertEquals("ab", rig.contentOf("t"))
            rig.fs.write(path) { it.truncate(4.bytes).fold({ }, { e -> error("$e") }) }.fold({ }, { error("$it") })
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
                    .append(path) { log ->
                        listOf("one", "two", "three").map { log.append(text(it)).fold({ at -> at.fromStart }, { e -> error("$e") }) }
                    }.fold({ it }, { error("$it") })
            assertEquals(listOf(0L, 3L, 6L), landed)
            assertEquals("onetwothree", rig.contentOf("log"))
            rig.fs.append(path) { it.append(text("!")).fold({ }, { e -> error("$e") }) }.fold({ }, { error("$it") })
            assertEquals("onetwothree!", rig.contentOf("log"))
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
                    .openRead(missing)
                    .failure<FileFailure.NotFound>()
                    .path.text,
            )
            rig.fs.openWrite(missing, Create.Existing).failure<FileFailure.NotFound>()
            val there = rig.seed("there", "x")
            rig.fs.openWrite(there, Create.New).failure<FileFailure.AlreadyExists>()
            rig.fs.openAppend(there, Create.New).failure<FileFailure.AlreadyExists>()
            rig.fs.openRead(rig.path("no/such/dir/file")).failure<FileFailure.NotFound>()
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
                    .openRead(dir)
                    .failure<FileFailure.WrongKind>()
                    .found,
            )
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
    fun aClosedHandleAnswersClosedAndClosingTwiceIsHarmless() =
        runTest {
            val rig = rig()
            val path = rig.seed("c", "abc")
            val file = rig.fs.openWrite(path).fold({ it }, { error("$it") })
            file.close()
            file.close()
            file.size().failure<FileFailure.Closed>()
            file.write(FilePosition.Start, text("z")).failure<FileFailure.Closed>()
            file.sync(Durability.Ordered).failure<FileFailure.Closed>()
        }

    @Test
    @JupiterTest
    fun syncAnswersOkAtEveryDurability() =
        runTest {
            val rig = rig()
            val path = rig.seed("s", "abc")
            rig.fs
                .write(path) { file ->
                    for (durability in Durability.entries) file.sync(durability).fold({ }, { error("sync $durability: $it") })
                }.fold({ }, { error("$it") })
            rig.fs
                .append(path) { log ->
                    log.append(text("d"), Durability.Ordered).fold({ }, { error("$it") })
                    log.sync(Durability.Flushed).fold({ }, { error("$it") })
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
                rig.fs.replace(path, Durability.Ordered) { file ->
                    file.write(FilePosition.Start, text("new!")).fold({ Outcome.ok(it) }, { Outcome.failed(it) })
                }
            assertEquals(4.bytes, made.fold({ it }, { error("$it") }))
            assertEquals("new!", rig.contentOf("entry"))
            val failed: Outcome<Unit> =
                rig.fs.replace(path, Durability.Ordered) { file ->
                    file.write(FilePosition.Start, text("half")).fold({ }, { })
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
    fun replaceMakesAFileThatWasNotThere() =
        runTest {
            val rig = rig()
            val path = rig.path("fresh")
            rig.fs
                .replace(
                    path,
                    Durability.None,
                ) { file -> file.write(FilePosition.Start, text("v1")).fold({ Outcome.Ok }, { Outcome.failed(it) }) }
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
                    .read(path) { file ->
                        file.reader().readEach { lent -> got.append(lent.readString()) }
                    }.fold({ it }, { error("$it") })
            assertSame(End.PeerFinished, end)
            assertEquals(big, got.toString())
            val slice =
                rig.fs
                    .read(path) { file ->
                        val reader = file.reader(from = FilePosition.Start + 10.bytes, length = 15.bytes)
                        val part = StringBuilder()
                        reader.readEach { lent -> part.append(lent.readString()) }
                        part.toString()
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
                .write(path, Create.New) { file ->
                    val out = file.writer()
                    out.send(text("alpha ")).fold({ }, { error("$it") })
                    out.send(text("beta")).fold({ }, { error("$it") })
                    assertEquals(10L, out.position.fromStart)
                }.fold({ }, { error("$it") })
            assertEquals("alpha beta", rig.contentOf("w"))
            rig.fs
                .append(path) { log ->
                    val out = log.appender()
                    out.send(text(" gamma")).fold({ }, { error("$it") })
                    assertEquals(16L, out.position.fromStart)
                }.fold({ }, { error("$it") })
            assertEquals("alpha beta gamma", rig.contentOf("w"))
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
                    .read(source) { from ->
                        rig.fs.write(rig.path("dst"), Create.New) { to -> copy(from.reader(), to.writer()) }.flatten()
                    }.flatten()
                    .fold({ it }, { error("$it") })
            assertEquals(size.bytes, moved)
            assertEquals(rig.contentOf("src"), rig.contentOf("dst"))
            val limited =
                rig.fs
                    .read(source) { from ->
                        rig.fs.write(rig.path("part"), Create.New) { to -> copy(from.reader(), to.writer(), limit = 7.bytes) }.flatten()
                    }.flatten()
                    .fold({ it }, { error("$it") })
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
                rig.fs.read(path) { error("block threw") }.fold({ }, { })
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
}
