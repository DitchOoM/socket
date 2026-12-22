package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import com.sun.management.UnixOperatingSystemMXBean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A caller cancelled while its call runs: the call ends first, then the caller is resumed with its cancellation. */
class JvmCancelledCallerTests {
    private val threads = HeldLane()
    private val fs = FileSystem(JvmFileEngine(FileLane(threads, capacity = 4)))

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun openDescriptors(): Long =
        (ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean)?.openFileDescriptorCount ?: 0L

    private suspend fun CoroutineScope.cancelledWhile(call: suspend () -> Unit) {
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { call() }
        threads.runOne()
        caller.cancelAndJoin()
    }

    @Test
    fun anOpenNobodyWaitsForLeavesNoDescriptor() =
        runTest {
            val file = path(Files.createTempFile("cancelled", ".bin").toString())
            // The classes an open loads are loaded before the count.
            launch(start = CoroutineStart.UNDISPATCHED) { fs.append(file) { Outcome.Ok }.fold({ }, { }) }.also { threads.runAll() }.join()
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
            cancelledWhile { fs.lock(dir).fold({ error("answered") }, { error("$it") }) }
            val again = FileSystem.System.lock(dir).fold({ it }, { error("$it") })
            assertIs<LockAnswer.Held>(again).lock.release()
        }
}
