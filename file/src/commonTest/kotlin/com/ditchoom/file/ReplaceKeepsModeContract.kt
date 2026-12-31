@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * What `replace` does to the permission bits of the file it replaces, on a platform that can tell them: the new file has the
 * old file's bits from its creation, so it is never wider, not even while it is written. Each platform says how to make a real
 * directory and how to read and set a mode ([modeOf], [setMode]) and a link.
 */
abstract class ReplaceKeepsModeContract {
    /** A fresh real directory, owned by the test. */
    protected abstract fun newDir(): String

    /** The permission bits (07777, so a setuid bit shows) of the file at [path], links not followed. */
    protected abstract fun modeOf(path: String): Int

    protected abstract fun setMode(
        path: String,
        mode: Int,
    )

    protected abstract fun makeLink(
        link: String,
        target: String,
    )

    protected abstract fun isLink(path: String): Boolean

    /** The group number of the file at [path]. */
    protected abstract fun groupOf(path: String): Long

    /** Makes the file at [path] belong to another group of this user, and answers that group's number; -1 when the user has no other. */
    protected abstract fun giveToAnotherGroup(path: String): Long

    private fun filePath(text: String): FilePath = FilePath.of(text).fold({ it }, { error("not a path: $text: $it") })

    private suspend fun seed(
        path: String,
        mode: Int,
    ) {
        FileSystem.System
            .write(filePath(path), Create.New) { write(FilePosition.Start, "old".toReadBuffer()) }
            .fold({ }, { error("seed failed: $it") })
        setMode(path, mode)
    }

    private suspend fun replaceWith(
        path: String,
        text: String,
        whileWriting: (String) -> Unit = {},
    ): Outcome<Unit, Failure> =
        FileSystem.System.replace(filePath(path), Durability.InSystem) {
            whileWriting("$path.replacing")
            write(FilePosition.Start, text.toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
        }

    @Test
    fun theReplacementHasTheOldFilesPermissions() =
        runTest {
            for (mode in listOf(384, 436, 416, 256)) { // 0600, 0664, 0640, 0400
                val path = "${newDir()}/entry"
                seed(path, mode)
                replaceWith(path, "new").fold({ }, { error("replace failed: $it") })
                assertEquals(mode, modeOf(path), "the mode after a replace")
            }
        }

    @Test
    fun theNewFileIsNeverWiderThanTheOldOneWhileItIsWritten() =
        runTest {
            val path = "${newDir()}/entry"
            seed(path, 384)
            var seen = -1
            replaceWith(path, "new") { seen = modeOf(it) }.fold({ }, { error("replace failed: $it") })
            assertEquals(384, seen, "the mode of the file being written")
            assertEquals(384, modeOf(path))
        }

    @Test
    fun withNoOldFileTheReplacementIsMadeAsAWriteMakesOne() =
        runTest {
            val dir = newDir()
            val written = "$dir/written"
            FileSystem.System
                .write(filePath(written), Create.New) { write(FilePosition.Start, "x".toReadBuffer()) }
                .fold({ }, { error("$it") })
            val replaced = "$dir/replaced"
            replaceWith(replaced, "new").fold({ }, { error("replace failed: $it") })
            assertEquals(modeOf(written), modeOf(replaced))
        }

    @Test
    fun aSymbolicLinkIsReplacedItselfAndTheNewFileHasTheBitsOfWhatItLedTo() =
        runTest {
            val dir = newDir()
            val target = "$dir/target"
            seed(target, 384)
            val link = "$dir/link"
            makeLink(link, target)
            replaceWith(link, "new").fold({ }, { error("replace failed: $it") })
            assertFalse(isLink(link), "the path is a plain file afterwards")
            assertEquals(384, modeOf(link), "with the bits of the file the link led to")
            assertEquals(384, modeOf(target), "the file the link led to is as it was")
            val left = ArrayList<String>()
            FileSystem.System.listEach(filePath(dir)) { p, _ -> left += p.name }.fold({ }, { error("$it") })
            assertEquals(listOf("link", "target"), left.sorted(), "nothing is left beside")
        }

    @Test
    fun aDanglingLinkCountsAsNoOldFile() =
        runTest {
            val dir = newDir()
            val written = "$dir/written"
            FileSystem.System
                .write(filePath(written), Create.New) { write(FilePosition.Start, "x".toReadBuffer()) }
                .fold({ }, { error("$it") })
            val link = "$dir/link"
            makeLink(link, "$dir/nothing-here")
            replaceWith(link, "new").fold({ }, { error("replace failed: $it") })
            assertFalse(isLink(link))
            assertEquals(modeOf(written), modeOf(link))
        }

    @Test
    fun setuidSetgidAndStickyAreNotCarriedToNewContent() =
        runTest {
            val path = "${newDir()}/entry"
            seed(path, 2541) // 04755
            replaceWith(path, "new").fold({ }, { error("replace failed: $it") })
            assertEquals(493, modeOf(path), "0755")
        }

    @Test
    fun theGroupIsKeptWithItsBits() =
        runTest {
            val path = "${newDir()}/entry"
            seed(path, 432) // 0660
            val group = giveToAnotherGroup(path)
            if (group < 0) return@runTest // this user has no second group here
            replaceWith(path, "new").fold({ }, { error("replace failed: $it") })
            assertEquals(group, groupOf(path), "the group of the old file")
            assertEquals(432, modeOf(path))
        }

    @Test
    fun aPlainWriteToANameEndingInReplacingIsAnOrdinaryWrite() =
        runTest {
            val dir = newDir()
            seed("$dir/x", 384)
            val plain = "$dir/plain"
            FileSystem.System
                .write(filePath(plain), Create.New) { write(FilePosition.Start, "x".toReadBuffer()) }
                .fold({ }, { error("$it") })
            val beside = "$dir/x.replacing"
            FileSystem.System
                .write(filePath(beside), Create.New) { write(FilePosition.Start, "x".toReadBuffer()) }
                .fold({ }, { error("$it") })
            assertEquals(modeOf(plain), modeOf(beside), "no mode is taken from x")
        }
}
