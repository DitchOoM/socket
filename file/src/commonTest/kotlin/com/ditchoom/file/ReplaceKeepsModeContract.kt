@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What `replace` does to the permission bits of the file it replaces, on a platform that can tell them: the new file has the
 * old file's bits from its creation, so it is never wider, not even while it is written. Each platform says how to make a real
 * directory and how to read and set a mode ([modeOf], [setMode]) and a link.
 */
abstract class ReplaceKeepsModeContract {
    /** A fresh real directory, owned by the test. */
    protected abstract fun newDir(): String

    /** The permission bits (07777) of the file at [path], links not followed. */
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
    ): Outcome<Unit> =
        FileSystem.System.replace(filePath(path), Durability.None) {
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
    fun aSymbolicLinkIsNotReplacedAndNothingIsLeftBeside() =
        runTest {
            val dir = newDir()
            val target = "$dir/target"
            seed(target, 384)
            val link = "$dir/link"
            makeLink(link, target)
            var ran = false
            val result = replaceWith(link, "new") { ran = true }
            val failure = result.fold({ error("a link was replaced") }, { it })
            assertIs<FileFailure.WrongKind>(failure)
            assertFalse(ran, "the block does not run")
            assertTrue(isLink(link), "the link is still a link")
            val left = ArrayList<String>()
            FileSystem.System.listEach(filePath(dir)) { p, _ -> left += p.name }.fold({ }, { error("$it") })
            assertEquals(listOf("link", "target"), left.sorted(), "nothing is left beside")
            assertEquals(384, modeOf(target))
        }
}
