package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileTypesTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun problem(text: String): PathProblem =
        FilePath.of(text).fold({
            error("$text was a path")
        }, { assertIs<FileFailure.InvalidPath>(it).why })

    // The unpaired surrogates are joined at run time: folded into a constant, Kotlin/JS can write one out as "?".
    @Test
    fun aPathIsRefusedOnlyForWhatNoFileSystemCanHold() {
        assertEquals(PathProblem.Empty, problem(""))
        assertEquals(PathProblem.ContainsNul, problem("a\u0000b"))
        assertEquals(PathProblem.NotUnicode, problem(charArrayOf('a', Char(0xD800), 'b').concatToString()))
        assertEquals(PathProblem.NotUnicode, problem(charArrayOf('a', Char(0xDC00)).concatToString()))
        assertEquals("a/😀", path("a/😀").text, "a surrogate pair is text")
    }

    @Test
    fun aPathKnowsItsNameItsParentAndItsSegments() {
        val p = path("/var/log/app.log")
        assertEquals("app.log", p.name)
        assertEquals(listOf("var", "log", "app.log"), p.segments)
        assertTrue(p.isAbsolute)
        assertEquals("/var/log", p.parent?.text)
        assertEquals("/var", p.parent?.parent?.text)
        assertEquals(FilePath.Root, p.parent?.parent?.parent)
        assertNull(FilePath.Root.parent)
        assertNull(path("single").parent)
        assertEquals("rel", path("rel/leaf").parent?.text)
    }

    @Test
    fun aJoinNeverEscapesItsDirectory() {
        assertEquals("/a/b/c", path("/a").resolve("b/c").fold({ it.text }, { error("$it") }))
        assertEquals("/a/b", path("/a/").resolve("b").fold({ it.text }, { error("$it") }))
        assertEquals(
            PathProblem.EscapesDirectory,
            assertIs<FileFailure.InvalidPath>(path("/a").resolve("../x").fold({ error("$it") }, { it })).why,
        )
        assertEquals(
            PathProblem.EscapesDirectory,
            assertIs<FileFailure.InvalidPath>(path("/a").resolve("/etc").fold({ error("$it") }, { it })).why,
        )
    }

    @Test
    fun aPositionPlusASizeIsAPositionAndTwoPositionsMakeASize() {
        val at = FilePosition.Start + 3.bytes
        assertEquals(3L, at.fromStart)
        assertEquals(10.bytes, (FilePosition.Start + 13.bytes) - at)
        assertTrue(at < FilePosition.Start + 4.bytes)
        assertEquals(FilePosition.Start, at.backBy(100.bytes), "no place is before the start")
        assertNull(FilePosition.ofOrNull(-1))
        assertEquals(5L, FilePosition.ofOrNull(5)?.fromStart)
        assertEquals(3_000_000_000L, (FilePosition.Start + 3_000_000_000L.bytes).fromStart, "a position passes 2 GiB")
    }

    @Test
    fun aPositionCannotBeNegativeOrWrap() {
        assertFailsWith<ArithmeticException> { FilePosition.endOf(com.ditchoom.buffer.ByteCount.MAX) + 1.bytes }
    }

    @Test
    fun aReadIsBytesOrTheEndInOneNumber() {
        assertEquals(7, ReadAt.got(7).count)
        assertTrue(ReadAt.End.isEnd)
        assertEquals(0, ReadAt.End.count)
        assertFailsWith<IllegalArgumentException> { ReadAt.got(0) }
    }

    @Test
    fun everyFailureIsInOneBranchAndNamesNoString() {
        val p = path("/x")
        val rejected: List<Any> =
            listOf(
                FileFailure.NotFound(p),
                FileFailure.AlreadyExists(p),
                FileFailure.AccessDenied(p),
                FileFailure.WrongKind(p, FileKind.Directory),
                FileFailure.NotEmpty(p),
                FileFailure.CrossDevice(p, p),
                FileFailure.ReadOnlyVolume,
                FileFailure.InvalidPath(PathProblem.Empty),
                FileFailure.Unsupported(FileFeature.FileSystem),
                FileFailure.Closed,
            )
        val unavailable: List<Any> =
            listOf(
                FileFailure.NoSpace(3.bytes),
                FileFailure.OutOfDescriptors(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(256))),
                FileFailure.Busy,
                FileFailure.Os(OsCode(5)),
                FileFailure.PlatformSaid("the volume went away"),
            )
        rejected.forEach {
            assertIs<Rejected>(it)
            assertIs<FileFailure>(it)
        }
        unavailable.forEach {
            assertIs<Unavailable>(it)
            assertIs<FileFailure>(it)
        }
        assertEquals("Failure/Unavailable/FileFailure.Os(code=OsCode(5))", FileFailure.Os(OsCode(5)).toString())
        assertEquals(
            "Failure/Unavailable/FileFailure.PlatformSaid(detail=the volume went away)",
            FileFailure.PlatformSaid("the volume went away").toString(),
        )
        assertEquals(3.bytes, FileFailure.NoSpace(3.bytes).written)
    }
}
