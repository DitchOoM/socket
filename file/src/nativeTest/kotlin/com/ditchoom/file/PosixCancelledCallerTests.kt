package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.dup
import platform.posix.open
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A caller cancelled while its call runs, on the real system: the call ends first, then the caller is resumed with its cancellation. */
class PosixCancelledCallerTests {
    private val threads = HeldLane()
    private val fs = FileSystem(PosixFileEngine(FileLane(threads, capacity = 4)))

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    /** The descriptor the next `open` of this process gets: the lowest free one. */
    private fun nextDescriptor(): Int = dup(0).also { close(it) }

    private suspend fun CoroutineScope.cancelledWhile(call: suspend () -> Unit) {
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { call() }
        threads.runOne()
        caller.cancelAndJoin()
    }

    @Test
    fun anOpenNobodyWaitsForLeavesNoDescriptor() =
        runTest {
            val file = path("${newTempDir()}/f")
            val before = nextDescriptor()
            cancelledWhile { fs.write<Unit>(file, Create.New) { error("ran") } }
            assertEquals(before, nextDescriptor(), "write")
            cancelledWhile { fs.read<Unit>(file) { error("ran") } }
            assertEquals(before, nextDescriptor(), "read")
            cancelledWhile { fs.append<Unit>(file) { error("ran") } }
            assertEquals(before, nextDescriptor(), "append")
        }

    @Test
    fun aLockNobodyWaitsForIsGivenUp() =
        runTest {
            val dir = path(newTempDir())
            cancelledWhile { fs.lock(dir).fold({ error("answered") }, { error("$it") }) }
            val again = FileSystem.System.lock(dir).fold({ it }, { error("$it") })
            assertIs<LockAnswer.Held>(again).lock.release()
        }

    @Test
    fun aReplaceCancelledAsItsNewFileIsMadeLeavesNothingBeside() =
        runTest {
            val dir = newTempDir()
            val replacing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    fs.replace(path("$dir/f"), Durability.None) { write(FilePosition.Start, "x".toReadBuffer()) }.fold({ }, { })
                }
            threads.runOne()
            replacing.cancel()
            finish(replacing)
            assertEquals(emptyList(), names(dir))
        }

    /** The name a rename frees may be another replace's the moment after: the one that was cancelled must not remove it. */
    @Test
    fun aReplaceCancelledAsItsFileIsRenamedLeavesTheNextOnesFileAlone() =
        runTest {
            val dir = newTempDir()
            val replacing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    fs.replace(path("$dir/f"), Durability.None) { Outcome.Ok }.fold({ }, { })
                }
            threads.runOne()
            // The open's answer, then the rename.
            while (threads.waiting == 0) yield()
            threads.runOne()
            // Before the caller hears of the rename.
            close(open("$dir/f.replacing", O_WRONLY or O_CREAT or O_EXCL, 420).also { check(it >= 0) })
            replacing.cancel()
            finish(replacing)
            assertEquals(listOf("f", "f.replacing"), names(dir))
        }

    private suspend fun finish(job: Job) {
        while (!job.isCompleted) {
            threads.runAll()
            yield()
        }
    }

    private suspend fun names(dir: String): List<String> {
        val names = ArrayList<String>()
        FileSystem.System.listEach(path(dir)) { entry, _ -> names += entry.name }.fold({ }, { error("$it") })
        return names.sorted()
    }
}
