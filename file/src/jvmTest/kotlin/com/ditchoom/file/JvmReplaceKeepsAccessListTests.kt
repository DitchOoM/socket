package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclFileAttributeView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** `replace` keeps the old file's access list where that is the only access a volume has (Windows). */
class JvmReplaceKeepsAccessListTests {
    private fun listOf(p: Path): List<AclEntry> = Files.getFileAttributeView(p, AclFileAttributeView::class.java).acl

    @Test
    fun theNewFileHasTheOldOnesAccessListFromBeforeTheBlockRuns() =
        runTest {
            assumeTrue("only Windows has files with an access list and no POSIX permissions", onWindows)
            val dir = Files.createTempDirectory("replace-acl")
            val old = Files.write(dir.resolve("f"), "old".toByteArray())
            val byDefault = listOf(old)
            val owner = Files.getOwner(old)
            val view = Files.getFileAttributeView(old, AclFileAttributeView::class.java)
            // Its owner alone, by an entry of the file's own: what a new file in this directory does not get by itself.
            view.acl = byDefault.filter { it.principal() == owner }.ifEmpty { byDefault.take(1) }
            val narrowed = listOf(old)
            assertNotEquals(byDefault, narrowed)
            var whileWritten = emptyList<AclEntry>()
            FileSystem.System
                .replace(FilePath.of("$old".replace('\\', '/')).fold({ it }, { error("$it") }), Durability.InSystem) {
                    whileWritten = listOf(Paths.get(path.text))
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            assertEquals("new", String(Files.readAllBytes(old)))
            assertEquals(narrowed, whileWritten, "the file being written")
            assertEquals(narrowed, listOf(old), "the file afterwards")
        }
}
