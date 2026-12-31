package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The move the JVM engine makes on Windows, over real files; its rules run on every host. */
class JvmMovesTests {
    private val at = FilePath.of("/somewhere/from").fold({ it }, { error("$it") })
    private val onto = FilePath.of("/somewhere/to").fold({ it }, { error("$it") })

    private val dir: Path = Files.createTempDirectory("moves")

    @org.junit.After
    fun nothingIsLeft() {
        dir.toFile().deleteRecursively()
    }

    private fun file(name: String): Path = Files.write(dir.resolve(name), name.toByteArray())

    private fun directory(name: String): Path = Files.createDirectory(dir.resolve(name))

    private fun names(): List<String> = Files.list(dir).use { all -> all.map { "${it.fileName}" }.toList() }

    private fun movedOnWindows(
        from: Path,
        to: Path,
    ): Outcome<Unit, Failure> = moved(from, to, at, onto, onWindows = true)

    private inline fun <reified F> Outcome<Unit, Failure>.refusal(): F = assertIs<F>(fold({ error("the move was made") }, { it }))

    @Test
    fun aFileMadeAtTheTargetRightBeforeADirectoryIsMovedThereIsKept() {
        val source = directory("source")
        Files.write(source.resolve("child"), "child".toByteArray())
        val target = dir.resolve("target")
        val other = OtherProgramFileSystem { file("target") }
        val why = movedOnWindows(other.path(source), other.path(target)).refusal<FileFailure.WrongKind>()
        assertEquals(onto to FileKind.File, why.path to why.found)
        assertEquals("target", String(Files.readAllBytes(target)), "what the other program wrote")
        assertTrue(Files.exists(source.resolve("child")), "the directory is where it was")
    }

    @Test
    fun aDirectoryIsNotMovedOntoAFile() {
        val source = directory("source")
        val target = file("target")
        val why = movedOnWindows(source, target).refusal<FileFailure.WrongKind>()
        assertEquals(onto to FileKind.File, why.path to why.found)
        assertEquals("target", String(Files.readAllBytes(target)))
        assertTrue(Files.isDirectory(source))
    }

    @Test
    fun aDirectoryIsNotMovedOntoAnother() {
        val source = directory("source")
        val target = directory("target")
        assertEquals(onto, movedOnWindows(source, target).refusal<FileFailure.AlreadyExists>().path)
        Files.createFile(target.resolve("child"))
        assertEquals(onto, movedOnWindows(source, target).refusal<FileFailure.NotEmpty>().path)
        assertTrue(Files.isDirectory(source))
    }

    @Test
    fun aDirectoryIsMovedWithWhatIsInIt() {
        val source = directory("source")
        Files.createFile(source.resolve("child"))
        assertEquals(Outcome.Ok, movedOnWindows(source, dir.resolve("target")))
        assertTrue(Files.exists(dir.resolve("target").resolve("child")))
        assertFalse(Files.exists(source))
    }

    /** The JDK's plain move calls this one done and renames nothing. */
    @Test
    fun aDirectoryWhoseNameChangesOnlyItsCaseIsRenamed() {
        val source = directory("Name")
        Files.createFile(source.resolve("child"))
        assertEquals(Outcome.Ok, movedOnWindows(source, dir.resolve("name")))
        assertEquals(listOf("name"), names())
        assertTrue(Files.exists(dir.resolve("name").resolve("child")))
    }

    @Test
    fun aFileReplacesAFile() {
        val target = file("target")
        assertEquals(Outcome.Ok, movedOnWindows(file("source"), target))
        assertEquals("source", String(Files.readAllBytes(target)))
        assertEquals(listOf("target"), names())
    }

    @Test
    fun aMoveOfNothingFindsNothing() {
        assertEquals(at, movedOnWindows(dir.resolve("missing"), dir.resolve("target")).refusal<FileFailure.NotFound>().path)
    }

    // ---- what the rename says of an obstacle, read again ----------------------------------------------------------------

    private val denied = FileFailure.AccessDenied(at)

    private fun named(
        from: AtEnd,
        to: AtEnd,
        hasEntries: Boolean = false,
    ) = obstacleOnWindows(denied, from, to, onto) { hasEntries }

    @Test
    fun aDenialNamesWhatIsInTheWay() {
        assertEquals<Any>(FileFailure.WrongKind(onto, FileKind.Directory), named(AtEnd.Other, AtEnd.Directory))
        assertEquals<Any>(FileFailure.WrongKind(onto, FileKind.File), named(AtEnd.Directory, AtEnd.Other))
        assertEquals<Any>(FileFailure.NotEmpty(onto), named(AtEnd.Directory, AtEnd.Directory, hasEntries = true))
        assertEquals<Any>(FileFailure.AlreadyExists(onto), named(AtEnd.Directory, AtEnd.Directory))
    }

    @Test
    fun aDenialWithNoObstacleBehindItAndEveryOtherFailureAreToldAsTheyWere() {
        for (from in AtEnd.entries) assertEquals<Any>(denied, named(from, AtEnd.Nothing))
        for (from in AtEnd.entries) assertEquals<Any>(denied, named(from, AtEnd.Unreadable))
        assertEquals<Any>(denied, named(AtEnd.Other, AtEnd.Other))
        val missing = FileFailure.NotFound(at)
        assertEquals<Any>(missing, obstacleOnWindows(missing, AtEnd.Directory, AtEnd.Other, onto) { true })
    }

    // ---- a file that must be new ----------------------------------------------------------------------------------------

    /** What Windows throws where a directory has the name; the forced denial makes every host say it. */
    @Test
    fun aDeniedCreateWithSomethingAtTheNameIsANameThatIsTaken() {
        val taken = directory("taken")
        val denial = AccessDeniedException("$taken")
        assertEquals<Any?>(denial, assertFailsWith<FileAlreadyExistsException> { madeNew(taken) { throw denial } }.cause)
        val free = dir.resolve("free")
        assertFailsWith<AccessDeniedException> { madeNew(free) { throw AccessDeniedException("$free") } }
        assertFailsWith<AccessDeniedException> { madeAs(Create.Existing, taken) { throw denial } }
    }
}
