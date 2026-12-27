package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** Node's calls cannot be taken back, so a cancelled caller sees their answer and lets go of what they made. */
class NodeCancelledCallerTests {
    private val system = FileSystem.System

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun freshDir(): String = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'file-cancel-'))") as String

    /** The descriptor the next open of this process gets: the lowest free one. */
    private fun nextDescriptor(): Int {
        val fd = fs.openSync("/dev/null", "r") as Int
        fs.closeSync(fd)
        return fd
    }

    @Test
    fun anOpenAndALockOfACancelledCallerLeaveNothingHeld() =
        runTest {
            val dir = freshDir()
            val before = nextDescriptor()
            launch(start = CoroutineStart.UNDISPATCHED) { system.write(path("$dir/f")) { Outcome.Ok }.fold({ }, { }) }.cancelAndJoin()
            launch(start = CoroutineStart.UNDISPATCHED) { system.append(path("$dir/f")) { Outcome.Ok }.fold({ }, { }) }.cancelAndJoin()
            launch(start = CoroutineStart.UNDISPATCHED) { system.read(path("$dir/f")) { Outcome.Ok }.fold({ }, { }) }.cancelAndJoin()
            launch(start = CoroutineStart.UNDISPATCHED) {
                assertIs<FileLock>(system.engine.lock(path(dir)).fold<Any>({ it }, { it })).release()
            }.cancelAndJoin()
            assertEquals(before, nextDescriptor())
            assertIs<FileLock>(system.engine.lock(path(dir)).fold<Any>({ it }, { it })).release()
        }

    /** libuv cannot take a call back, so its descriptor must not be closed under it: the next open would get the number, and the bytes. */
    @Test
    fun aCancelledWriteLandsInItsOwnFileThoughAnotherIsOpenedMeanwhile() =
        runTest {
            val dir = freshDir()
            val real = fs.write
            val asked = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            fs.write = { fd: dynamic, view: dynamic, from: dynamic, count: dynamic, at: dynamic, cb: dynamic ->
                asked.complete(Unit)
                go.invokeOnCompletion { real.call(fs, fd, view, from, count, at, cb) }
            }
            try {
                val writing =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        system.write(path("$dir/a")) { write(FilePosition.Start, "MEANT-FOR-A".toReadBuffer()) }.fold({ }, { })
                    }
                asked.await()
                writing.cancel()
                // Time for a caller that does not wait to leave its block, and for its close.
                repeat(3) { suspendCoroutine { cont -> fs.stat(dir) { _: dynamic, _: dynamic -> cont.resume(Unit) } } }
                val other = fs.openSync("$dir/b", "w+") as Int
                assertFalse(writing.isCompleted, "its buffer is still being read")
                go.complete(Unit)
                writing.join()
                fs.closeSync(other)
            } finally {
                fs.write = real
            }
            assertEquals("MEANT-FOR-A" to "", fs.readFileSync("$dir/a", "utf8") as String to fs.readFileSync("$dir/b", "utf8") as String)
        }
}
