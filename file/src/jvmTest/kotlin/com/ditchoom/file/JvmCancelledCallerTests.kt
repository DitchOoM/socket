package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import com.sun.management.UnixOperatingSystemMXBean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** A caller cancelled while its call runs: the call ends first, then the caller is resumed with its cancellation. */
class JvmCancelledCallerTests {
    private val threads = HeldLane()
    private val fs = FileSystem(JvmFileEngine(FileLane(threads, capacity = 4)))

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun openDescriptors(): Long =
        (ManagementFactory.getOperatingSystemMXBean() as UnixOperatingSystemMXBean).openFileDescriptorCount

    private suspend fun CoroutineScope.cancelledWhile(call: suspend () -> Unit) {
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { call() }
        threads.runOne()
        caller.cancel()
        threads.finish(caller)
    }

    @Test
    fun anOpenNobodyWaitsForLeavesNoDescriptor() =
        runTest {
            assumeNotWindows("count of open descriptors, which is all this test reads")
            val file = path(Files.createTempFile("cancelled", ".bin").toString())
            // The classes an open loads are loaded before the count.
            launch(start = CoroutineStart.UNDISPATCHED) { fs.append(file) { Outcome.Ok }.fold({ }, { }) }.also { threads.finish(it) }
            val before = openDescriptors()
            repeat(50) {
                cancelledWhile { fs.write<Unit>(file) { error("ran") } }
                cancelledWhile { fs.read<Unit>(file) { error("ran") } }
                cancelledWhile { fs.append<Unit>(file) { error("ran") } }
            }
            assertEquals(before, openDescriptors())
        }

    @Test
    fun aLockNobodyWaitsForIsGivenUp() =
        runTest {
            val dir = path(Files.createTempDirectory("cancelled").toString())
            cancelledWhile { fs.engine.lock(dir).fold({ error("answered") }, { error("$it") }) }
            val again =
                FileSystem.System.engine
                    .lock(dir)
                    .fold<Any>({ it }, { it })
            assertIs<FileLock>(again).release()
        }

    /** A close can wait for a network volume to take what was written, so it is no work for the caller's thread. */
    @Test
    fun theCloseThatEndsABlockRunsOnTheLane() =
        runTest {
            val file = path(Files.createTempFile("closing", ".bin").toString())
            val caller = launch(start = CoroutineStart.UNDISPATCHED) { fs.write(file) { Outcome.Ok }.fold({ }, { error("$it") }) }
            threads.runOne()
            while (threads.waiting == 0 && !caller.isCompleted) yield()
            assertFalse(caller.isCompleted)
            threads.finish(caller)
        }
}
