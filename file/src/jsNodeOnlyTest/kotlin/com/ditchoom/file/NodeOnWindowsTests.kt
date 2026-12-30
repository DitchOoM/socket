package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What the Node engine makes of Windows' answers, on every host: `process.platform` says `win32` and the one call each test is about answers as
 * libuv does there (measured with Node 24 on Windows 11). The files are real.
 */
class NodeOnWindowsTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private val dir = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'file-windows-'))") as String

    private fun denial(): dynamic = js("Object.assign(new Error('EPERM'), {code: 'EPERM', errno: -4048})")

    private suspend fun onWindows(block: suspend () -> Unit) {
        val process: dynamic = js("process")
        val real = js("Object.getOwnPropertyDescriptor(process, 'platform')")
        js("Object.defineProperty(process, 'platform', {value: 'win32', configurable: true})")
        try {
            block()
        } finally {
            js("Object").defineProperty(process, "platform", real)
        }
    }

    /** A rename that does what `MoveFileEx` does with its replace flag: a file at the target goes, and a directory there is a denial. */
    private suspend fun withWindowsRename(block: suspend () -> Unit) {
        val real = fs.rename
        fs.rename = { from: dynamic, to: dynamic, cb: dynamic ->
            val there = fs.lstatSync(to, js("({throwIfNoEntry: false})"))
            if (there != undefined && there.isDirectory() as Boolean) {
                cb(denial())
            } else {
                if (there != undefined) fs.unlinkSync(to)
                real.call(fs, from, to, cb)
            }
        }
        try {
            onWindows(block)
        } finally {
            fs.rename = real
        }
    }

    private suspend fun refused(
        from: String,
        to: String,
    ): Any = FileSystem.System.move(path("$dir/$from"), path("$dir/$to")).fold({ error("moved") }, { it })

    @Test
    fun aMoveNamesWhatIsInTheWayAndLeavesItThere() =
        runTest {
            fs.writeFileSync("$dir/file", "file")
            fs.mkdirSync("$dir/empty")
            fs.mkdirSync("$dir/full")
            fs.writeFileSync("$dir/full/child", "")
            withWindowsRename {
                assertEquals<Any>(FileFailure.WrongKind(path("$dir/file"), FileKind.File), refused("empty", "file"))
                assertEquals<Any>(FileFailure.WrongKind(path("$dir/empty"), FileKind.Directory), refused("file", "empty"))
                assertEquals<Any>(FileFailure.NotEmpty(path("$dir/full")), refused("empty", "full"))
                assertEquals<Any>(FileFailure.AlreadyExists(path("$dir/empty")), refused("full", "empty"))
                assertEquals<Any>(FileFailure.NotFound(path("$dir/missing")), refused("missing", "file"))
            }
            assertEquals("file", fs.readFileSync("$dir/file", "utf8") as String)
        }

    /** What cannot be looked at could be a file, which the rename would replace with the directory. */
    @Test
    fun aDirectoryIsNotMovedToAPathThatCannotBeLookedAt() =
        runTest {
            fs.mkdirSync("$dir/source")
            fs.writeFileSync("$dir/file", "file")
            val real = fs.lstat
            fs.lstat = { at: dynamic, cb: dynamic -> if (at == "$dir/file") cb(denial()) else real.call(fs, at, cb) }
            try {
                withWindowsRename { assertEquals(path("$dir/file"), assertIs<FileFailure.AccessDenied>(refused("source", "file")).path) }
            } finally {
                fs.lstat = real
            }
            assertEquals("file", fs.readFileSync("$dir/file", "utf8") as String)
        }

    /** Real calls only, on the host's own system: libuv says EEXIST for this on Windows too, where the JDK is told of a denial. */
    @Test
    fun aDirectoryAtTheNewFilesNameIsSkipped() =
        runTest {
            fs.writeFileSync("$dir/f", "old")
            fs.mkdirSync("$dir/f.replacing")
            FileSystem.System
                .replace(path("$dir/f"), Durability.InSystem) {
                    assertEquals("f.replacing-1", this.path.name)
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            assertEquals("new", fs.readFileSync("$dir/f", "utf8") as String)
        }
}
