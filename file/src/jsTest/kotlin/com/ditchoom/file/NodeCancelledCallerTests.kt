package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
                assertIs<LockAnswer.Held>(system.lock(path(dir)).fold({ it }, { error("$it") })).lock.release()
            }.cancelAndJoin()
            assertEquals(before, nextDescriptor())
            assertIs<LockAnswer.Held>(system.lock(path(dir)).fold({ it }, { error("$it") })).lock.release()
        }
}
